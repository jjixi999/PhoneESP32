#!/usr/bin/env python3
"""Compiles ESP32 projects for the PE32C app. Standard library only.

  Server:   python3 pe32c_build_server.py [--key SECRET] [--port 8532]
  One-off:  python3 pe32c_build_server.py --project DIR --chip esp32 --out firmware.zip

Needs PlatformIO (pio), arduino-cli with the esp32 core, or ESP-IDF (idf.py) on PATH,
depending on the project. Building runs code from the project: only build what you trust.
"""
import argparse, configparser, hmac, io, json, pathlib, re, secrets, shutil, subprocess, sys, tempfile, threading, zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

CHIPS = ("esp32", "esp32s2", "esp32s3", "esp32c3", "esp32c6")
MAX_BYTES = 100 * 1024 * 1024
TIMEOUT = 20 * 60


class BuildError(Exception):
    pass


def safe_extract(data, dest):
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        total = 0
        for i in z.infolist():
            name = i.filename.replace("\\", "/")
            if name.startswith("/") or re.match(r"[A-Za-z]:", name) or ".." in name.split("/"):
                raise BuildError("unsafe path in ZIP: " + i.filename)
            total += i.file_size
        if total > MAX_BYTES or len(z.infolist()) > 3000:
            raise BuildError("ZIP is too large")
        z.extractall(dest)


def find_project(root):
    found = []
    for f in root.rglob("*"):
        if any(p in (".pio", ".git", "__MACOSX", "build") for p in f.relative_to(root).parts[:-1]) or not f.is_file():
            continue
        if f.name == "platformio.ini":
            found.append((len(f.parts), 0, "pio", f.parent))
        elif f.name == "CMakeLists.txt" and re.search(r"(?im)^\s*project\s*\(", f.read_text(errors="replace")):
            found.append((len(f.parts), 1, "idf", f.parent))
        elif f.suffix.lower() == ".ino":
            found.append((len(f.parts), 2, "arduino", f.parent))
    if not found:
        raise BuildError("no platformio.ini, ESP-IDF CMakeLists.txt or .ino sketch found")
    best = min(found, key=lambda x: (x[0], x[1], str(x[3])))
    return best[2], best[3]


def run(cmd, cwd, log):
    log("$ " + " ".join(map(str, cmd)))
    try:
        p = subprocess.Popen(cmd, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
    except FileNotFoundError:
        raise BuildError(f"{cmd[0]} is not installed on the build computer")
    timer = threading.Timer(TIMEOUT, p.kill)
    timer.start()
    try:
        for line in p.stdout:
            log(line.rstrip())
        if p.wait() != 0:
            raise BuildError(f"{cmd[0]} exited with code {p.returncode} (see log)")
    finally:
        timer.cancel()


def newest(paths):
    paths = [p for p in paths if p.is_file()]
    return max(paths, key=lambda p: p.stat().st_mtime) if paths else None


def boot_offset(chip):
    return 0x1000 if chip in ("esp32", "esp32s2") else 0


def app_offset(table):
    """First application partition in a binary partition table."""
    data = table.read_bytes()
    apps = []
    for i in range(0, len(data) - 31, 32):
        if data[i:i + 2] != b"\xaa\x50":
            break
        if data[i + 2] == 0:
            apps.append((data[i + 3], int.from_bytes(data[i + 4:i + 8], "little")))
    if not apps:
        raise BuildError("partition table has no app partition")
    return min(apps)[1]


def build(project_root, chip, env, work, log, allow_scripts=False, usb_cdc=False):
    """Returns [(offset, file)] for the built firmware."""
    kind, project = find_project(project_root)
    log(f"Project type: {kind}, target: {chip}")
    if kind == "pio":
        ini = configparser.ConfigParser(interpolation=None, inline_comment_prefixes=(";", "#"), strict=False)
        ini.read(project / "platformio.ini")
        if not allow_scripts and any("extra_scripts" in ini[s] for s in ini.sections()):
            raise BuildError("project uses extra_scripts; restart the server with --allow-scripts if you trust it")
        envs = [s[4:] for s in ini.sections() if s.startswith("env:")]
        env = env or (envs[0] if envs else None)
        if env not in envs:
            raise BuildError("unknown PlatformIO environment")
        run(["pio", "run", "-d", str(project), "-e", env], project, log)
        out = project / ".pio" / "build" / env
        core = pathlib.Path.home() / ".platformio" / "packages"
        boot0 = newest(core.glob("framework-arduinoespressif32*/tools/partitions/boot_app0.bin"))
        boot, table, app = out / "bootloader.bin", out / "partitions.bin", out / "firmware.bin"
    elif kind == "arduino":
        sketch = project / (project.name + ".ino")
        if not sketch.exists():
            inos = sorted(project.glob("*.ino"))
            if len(inos) != 1:
                raise BuildError("name the main sketch after its folder")
            # arduino-cli requires folder and sketch names to match.
            staged = work / inos[0].stem
            shutil.copytree(project, staged)
            project, sketch = staged, staged / inos[0].name
        fqbn = f"esp32:esp32:{chip}"
        if not (project / "partitions.csv").exists():
            fqbn += ":PartitionScheme=min_spiffs"  # two 1.9 MB OTA slots
        if usb_cdc and chip != "esp32":
            fqbn += (",%s" if ":PartitionScheme" in fqbn else ":%s") % "CDCOnBoot=cdc"
        out = work / "arduino-out"
        run(["arduino-cli", "compile", "--fqbn", fqbn, "--output-dir", str(out), str(project)], project, log)
        data = subprocess.run(["arduino-cli", "config", "get", "directories.data"], capture_output=True, text=True).stdout.strip()
        boot0 = newest(pathlib.Path(data).glob("packages/esp32/hardware/esp32/*/tools/partitions/boot_app0.bin")) if data else None
        boot, table, app = (out / f"{sketch.name}{s}" for s in (".bootloader.bin", ".partitions.bin", ".bin"))
    else:
        run(["idf.py", "set-target", chip], project, log)
        run(["idf.py", "build"], project, log)
        args = json.loads((project / "build" / "flasher_args.json").read_text())
        return [(int(o, 0), project / "build" / f) for o, f in args["flash_files"].items()]
    for f in (boot, table, app):
        if not f.is_file():
            raise BuildError(f"build finished but {f.name} is missing")
    parts = [(boot_offset(chip), boot), (0x8000, table), (app_offset(table), app)]
    if boot0:
        parts.append((0xE000, boot0))
    return parts


def package(parts, chip):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
        manifest = {"chip": chip, "parts": []}
        for offset, f in sorted(parts):
            name = f"{offset:06x}-{f.name}"
            z.write(f, name)
            manifest["parts"].append({"offset": offset, "path": name})
        z.writestr("pe32c.json", json.dumps(manifest, indent=2))
    return buf.getvalue()


jobs = {}
build_lock = threading.Lock()  # toolchains share caches, so build one at a time


def work_job(job, data, chip, env, allow):
    def log(line):
        job["log"].append(line)
    try:
        with build_lock, tempfile.TemporaryDirectory() as tmp:
            tmp = pathlib.Path(tmp)
            (tmp / "src").mkdir()
            safe_extract(data, tmp / "src")
            job["artifact"] = package(build(tmp / "src", chip, env, tmp, log, allow), chip)
        job["state"] = "done"
    except Exception as e:  # report every failure to the phone
        job["error"] = str(e)
        job["state"] = "failed"


def version(cmd):
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=30).stdout.strip().splitlines()[0]
    except Exception:
        return "not installed"


def make_server(key, port, host="0.0.0.0", allow=False):
    class Handler(BaseHTTPRequestHandler):
        def send(self, code, body, kind="application/json"):
            if isinstance(body, (dict, list)):
                body = json.dumps(body).encode()
            self.send_response(code)
            self.send_header("Content-Type", kind)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def authorised(self):
            if hmac.compare_digest(self.headers.get("X-PE32C-Key", "").encode(), key.encode()):
                return True
            self.send(401, {"error": "wrong key"})
            return False

        def do_GET(self):
            if not self.authorised():
                return
            path, _, query = self.path.partition("?")
            bits = path.strip("/").split("/")
            if bits == ["env"]:
                return self.send(200, {"platformio": version(["pio", "--version"]),
                                       "arduino_cli": version(["arduino-cli", "version"]),
                                       "idf": version(["idf.py", "--version"])})
            job = jobs.get(bits[1]) if len(bits) >= 2 and bits[0] == "jobs" else None
            if not job:
                return self.send(404, {"error": "not found"})
            if bits[2:] == ["artifact"] and job["state"] == "done":
                return self.send(200, job["artifact"], "application/zip")
            state = job["state"]  # read before the log, so "done" never hides late lines
            start = int(query[5:]) if query.startswith("from=") and query[5:].isdigit() else 0
            lines = job["log"][start:start + 200]
            if start + len(lines) < len(job["log"]):
                state = "running"
            self.send(200, {"state": state, "log": "\n".join(lines), "next": start + len(lines), "error": job.get("error", "")})

        def do_POST(self):
            if not self.authorised():
                return
            length = int(self.headers.get("Content-Length", 0))
            chip = self.headers.get("X-PE32C-Chip", "")
            if self.path != "/build" or chip not in CHIPS or not 0 < length <= MAX_BYTES:
                return self.send(400, {"error": "bad request"})
            data = self.rfile.read(length)
            job_id = secrets.token_hex(8)
            while len(jobs) >= 8:
                jobs.pop(next(iter(jobs)))
            jobs[job_id] = {"state": "running", "log": []}
            threading.Thread(target=work_job, args=(jobs[job_id], data, chip, self.headers.get("X-PE32C-Env"), allow), daemon=True).start()
            self.send(200, {"id": job_id})

    return ThreadingHTTPServer((host, port), Handler)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--key")
    ap.add_argument("--port", type=int, default=8532)
    ap.add_argument("--allow-scripts", action="store_true", help="permit PlatformIO extra_scripts")
    ap.add_argument("--project")
    ap.add_argument("--chip", choices=CHIPS)
    ap.add_argument("--out")
    ap.add_argument("--usb-cdc", action="store_true", help="Arduino: send Serial to the native USB port")
    a = ap.parse_args()
    if a.project:
        if not (a.chip and a.out):
            ap.error("--project needs --chip and --out")
        with tempfile.TemporaryDirectory() as tmp:
            src = pathlib.Path(tmp) / "src" / pathlib.Path(a.project).resolve().name
            shutil.copytree(a.project, src, ignore=shutil.ignore_patterns(".pio", "build", ".git"))
            try:
                data = package(build(src.parent, a.chip, None, pathlib.Path(tmp), print, a.allow_scripts, a.usb_cdc), a.chip)
            except BuildError as e:
                sys.exit(f"Build failed: {e}")
            pathlib.Path(a.out).write_bytes(data)
        return
    key = a.key or secrets.token_hex(8)
    print(f"PE32C build server on port {a.port}\nKey: {key}\nIn the app: Settings > Build environment.")
    make_server(key, a.port, allow=a.allow_scripts).serve_forever()


if __name__ == "__main__":
    main()
