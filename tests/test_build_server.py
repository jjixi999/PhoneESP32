"""Runs the build server against a stand-in arduino-cli (no real compiler involved)."""
import io, json, os, pathlib, stat, sys, tempfile, threading, time, unittest, urllib.error, urllib.request, zipfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "tools"))
import pe32c_build_server as server

FAKE = r'''#!/usr/bin/env python3
import sys, pathlib
a = sys.argv[1:]
if a[0] == "compile":
    out = pathlib.Path(a[a.index("--output-dir") + 1]); out.mkdir(parents=True)
    name = pathlib.Path(a[-1]).name + ".ino"
    table = b"\xaa\x50\x00\x10" + (0x10000).to_bytes(4, "little") + (0x1E0000).to_bytes(4, "little") + bytes(20)
    for suffix, data in ((".bootloader.bin", b"boot"), (".partitions.bin", table), (".bin", b"app")):
        (out / (name + suffix)).write_bytes(data)
    print("compiled", a[a.index("--fqbn") + 1])
'''


def zipped(files):
    b = io.BytesIO()
    with zipfile.ZipFile(b, "w") as z:
        for n, d in files.items():
            z.writestr(n, d)
    return b.getvalue()


class BuildServerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        fake = pathlib.Path(cls.tmp.name) / "arduino-cli"
        fake.write_text(FAKE)
        fake.chmod(fake.stat().st_mode | stat.S_IEXEC)
        os.environ["PATH"] = cls.tmp.name + os.pathsep + os.environ["PATH"]
        cls.http = server.make_server("k", 0, "127.0.0.1")
        cls.http.RequestHandlerClass.log_message = lambda *a: None
        threading.Thread(target=cls.http.serve_forever, daemon=True).start()
        cls.url = f"http://127.0.0.1:{cls.http.server_port}"

    @classmethod
    def tearDownClass(cls):
        cls.http.shutdown()
        cls.tmp.cleanup()

    def call(self, path, data=None, key="k", headers=None):
        r = urllib.request.Request(self.url + path, data, {"X-PE32C-Key": key, **(headers or {})})
        with urllib.request.urlopen(r) as res:
            return res.read()

    def job(self, files, chip="esp32s3"):
        job = json.loads(self.call("/build", zipped(files), headers={"X-PE32C-Chip": chip}))["id"]
        for _ in range(100):
            state = json.loads(self.call(f"/jobs/{job}"))
            if state["state"] != "running":
                return job, state
            time.sleep(0.05)
        self.fail("timed out")

    def test_build_and_download(self):
        job, state = self.job({"blink/blink.ino": "void setup(){}"})
        self.assertEqual("done", state["state"], state)
        with zipfile.ZipFile(io.BytesIO(self.call(f"/jobs/{job}/artifact"))) as z:
            manifest = json.loads(z.read("pe32c.json"))
        self.assertEqual("esp32s3", manifest["chip"])
        self.assertEqual([0, 0x8000, 0x10000], [p["offset"] for p in manifest["parts"]])

    def test_wrong_key(self):
        with self.assertRaises(urllib.error.HTTPError) as e:
            self.call("/env", key="bad")
        self.assertEqual(401, e.exception.code)

    def test_traversal_and_scripts_refused(self):
        self.assertIn("unsafe", self.job({"../x.ino": "1"})[1]["error"])
        ini = "[env:a]\nextra_scripts = evil.py\n"
        self.assertIn("extra_scripts", self.job({"p/platformio.ini": ini})[1]["error"])


if __name__ == "__main__":
    unittest.main()
