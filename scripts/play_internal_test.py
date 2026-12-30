#!/usr/bin/env python3
"""Tests scripts/play-internal.py against a pretend Google Play on this machine. Nothing is sent to Google."""
import http.server, json, os, pathlib, subprocess, sys, tempfile, threading, unittest

SCRIPT = pathlib.Path(__file__).with_name("play-internal.py")


class Play(http.server.BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def handle_it(self):
        s, path = self.server, self.path.split("?")[0].split("/edits", 1)[1]
        size = int(self.headers.get("Content-Length") or 0)
        data = self.rfile.read(size)
        s.calls.append((self.command, path, json.loads(data) if data.startswith(b"{") else len(data)))
        if s.drop and path.endswith(s.drop):
            return self.connection.close()
        code, body = 200, {}
        if (self.command, path) == ("POST", ""):
            body = {"id": "7"}
        elif path == "/7/tracks":
            body = {"tracks": [{"track": "internal", "releases": [{"versionCodes": ["11"]}]}, {"track": "production", "releases": [{"versionCodes": ["1"]}]}]}
        elif path == "/7/details":
            body = {"defaultLanguage": "en-GB"}
        elif path == "/7/bundles" and self.command == "POST":
            body = {"versionCode": s.sent}
        elif path == "/7:commit" and s.in_review:
            code, body = 400, {"error": {"message": "Changes are in review"}}
        answer = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Length", str(len(answer)))
        self.end_headers()
        self.wfile.write(answer)

    do_GET = do_POST = do_PUT = do_DELETE = handle_it


class PlayInternal(unittest.TestCase):
    def setUp(self):
        self.play = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Play)
        self.play.calls, self.play.sent, self.play.in_review, self.play.drop = [], 12, False, None
        threading.Thread(target=self.play.serve_forever, daemon=True).start()
        self.addCleanup(self.play.server_close)
        self.addCleanup(self.play.shutdown)
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.bundle = pathlib.Path(folder.name, "app.aab")
        self.bundle.write_bytes(b"bundle")

    def run_it(self, action, code="12", notes="", attempt="1"):
        env = {"PATH": os.environ["PATH"], "PLAY_API": f"http://127.0.0.1:{self.play.server_port}", "PLAY_TOKEN": "secret-token", "NOTES": notes, "NAME": "1.2 (1)",
               "GITHUB_RUN_ATTEMPT": attempt}
        done = subprocess.run([sys.executable, "-I", SCRIPT, action, self.bundle, code], env=env, capture_output=True, text=True, timeout=60)
        self.assertNotIn("secret-token", done.stdout + done.stderr)
        return done

    def test_uploads_with_the_text_in_the_listing_language(self):
        done = self.run_it("upload", notes="A new list.")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(self.play.calls[-2:], [
            ("PUT", "/7/tracks/internal", {"track": "internal", "releases": [
                {"name": "1.2 (1)", "versionCodes": ["12"], "status": "completed", "releaseNotes": [{"language": "en-GB", "text": "A new list."}]}]}),
            ("POST", "/7:commit", 0)])

    def test_a_try_out_changes_nothing(self):
        done = self.run_it("try")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertIn("Nothing was uploaded or changed", done.stdout)
        self.assertEqual([c[:2] for c in self.play.calls], [("POST", ""), ("GET", "/7/tracks"), ("GET", "/7/bundles"), ("DELETE", "/7")])

    def test_stops_before_the_upload(self):
        for action, code, notes, reason in (("upload", "11", "", "too low"), ("try", "11", "", "too low"), ("upload", "12", "x" * 501, "Google Play takes 500")):
            self.play.calls.clear()
            done = self.run_it(action, code, notes)
            self.assertEqual(done.returncode, 1)
            self.assertIn(reason, done.stderr)
            self.assertFalse([c for c in self.play.calls if c[0] == "PUT" or "commit" in c[1] or c[:2] == ("POST", "/7/bundles")])

    def test_a_lost_answer_and_a_second_try(self):
        self.play.drop = ":commit"
        done = self.run_it("upload")
        self.assertEqual(done.returncode, 1)
        self.assertIn("Google Play didn't answer", done.stderr)
        self.assertNotIn("Traceback", done.stderr)
        self.play.drop = None
        self.play.calls.clear()
        done = self.run_it("upload", code="11", attempt="2")   # the pretend track holds 11, as if the first try had arrived
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertIn("already, from the first try", done.stdout)
        self.assertEqual([c[0] for c in self.play.calls], ["POST", "GET", "DELETE"])

    def test_stops_when_google_is_reviewing_something(self):
        self.play.in_review = True
        done = self.run_it("upload")
        self.assertEqual(done.returncode, 1)
        self.assertIn("Changes are in review", done.stderr)


if __name__ == "__main__":
    unittest.main()
