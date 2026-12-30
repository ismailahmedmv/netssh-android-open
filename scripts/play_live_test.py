#!/usr/bin/env python3
"""Tests scripts/play-live.py against a pretend Google Play on this machine. Nothing is sent to Google."""
import http.server, json, os, pathlib, subprocess, sys, threading, unittest

SCRIPT = pathlib.Path(__file__).with_name("play-live.py")


def release(code, status="completed"):
    return {"versionCodes": [str(code)], "status": status}


class Play(http.server.BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def handle_it(self):
        s, path = self.server, self.path.split("?")[0].split("/edits", 1)[1]
        data = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        s.calls.append((self.command, path, json.loads(data) if data else None))
        code, body = 200, {}
        if (self.command, path) == ("POST", ""):
            body = {"id": "7"}
        elif path == "/7/tracks":
            body = {"tracks": [{"track": name, "releases": releases} for name, releases in s.tracks.items()]}
        elif path == "/7/details":
            body = {"defaultLanguage": "en-GB"}
        elif path == "/7:commit":
            s.behavior = self.path.split("?")[1]
            if s.in_review:
                code, body = 400, {"error": {"message": "Changes are in review"}}
        answer = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Length", str(len(answer)))
        self.end_headers()
        self.wfile.write(answer)

    do_GET = do_POST = do_PUT = do_DELETE = handle_it


class PlayLive(unittest.TestCase):
    def setUp(self):
        self.play = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Play)
        self.play.calls, self.play.in_review, self.play.behavior = [], False, None
        self.play.tracks = {"internal": [release(14)], "production": [release(1)]}
        threading.Thread(target=self.play.serve_forever, daemon=True).start()
        self.addCleanup(self.play.server_close)
        self.addCleanup(self.play.shutdown)

    def go(self, code="14", notes="A new list."):
        env = {"PATH": os.environ["PATH"], "PLAY_API": f"http://127.0.0.1:{self.play.server_port}", "PLAY_TOKEN": "secret-token", "NOTES": notes}
        done = subprocess.run([sys.executable, "-I", SCRIPT, code, "1.2"], env=env, capture_output=True, text=True, timeout=60)
        self.assertNotIn("secret-token", done.stdout + done.stderr)
        return done

    def assert_nothing_changed(self):
        self.assertFalse([c for c in self.play.calls if c[0] == "PUT" or "commit" in c[1]])

    def test_the_testers_version_goes_live_for_everyone(self):
        done = self.go()
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(self.play.calls[-2:], [
            ("PUT", "/7/tracks/production", {"track": "production", "releases": [
                {"name": "1.2", "versionCodes": ["14"], "status": "completed", "releaseNotes": [{"language": "en-GB", "text": "A new list."}]}]}),
            ("POST", "/7:commit", None)])
        self.assertEqual(self.play.behavior, "changesInReviewBehavior=ERROR_IF_IN_REVIEW")

    def test_only_what_the_testers_have(self):
        for tracks in ({"internal": [release(13)], "production": [release(1)]},
                       {"internal": [release(14, "draft")], "production": [release(1)]},
                       {"beta": [release(14)], "production": [release(1)]}):
            self.play.calls.clear()
            self.play.tracks = tracks
            done = self.go()
            self.assertEqual(done.returncode, 1)
            self.assertIn("isn't with the internal testers", done.stdout)
            self.assert_nothing_changed()

    def test_stops_for_an_unfinished_or_newer_release(self):
        for production, reason in (([release(1), release(13, "inProgress")], "unfinished release (13)"), ([release(1), release(14, "draft")], "unfinished release (14)"),
                                   ([release(15)], "too low"), ([release(14, "halted"), release(1)], "too low")):
            self.play.calls.clear()
            self.play.tracks["production"] = production
            done = self.go()
            self.assertEqual(done.returncode, 1)
            self.assertIn(reason, done.stdout)
            self.assert_nothing_changed()

    def test_twice_does_no_harm(self):
        self.play.tracks["production"] = [release(14)]
        done = self.go()
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertIn("already", done.stdout)
        self.assert_nothing_changed()

    def test_needs_a_text_that_fits(self):
        for notes in ("", "  ", "x" * 501):
            self.assertEqual(self.go(notes=notes).returncode, 1)
        self.assertEqual(self.play.calls, [])

    def test_stops_when_google_is_reviewing_something(self):
        self.play.in_review = True
        done = self.go()
        self.assertEqual(done.returncode, 1)
        self.assertIn("Changes are in review", done.stderr)


if __name__ == "__main__":
    unittest.main()
