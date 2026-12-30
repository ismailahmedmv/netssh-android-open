#!/usr/bin/env python3
"""Puts a version that the testers already have live on Google Play, for everyone. Used by .github/workflows/play-live.yml.

    play-live.py CODE VERSION    needs PLAY_TOKEN, a Google access token for the Play Developer API, and NOTES: what's new

It builds, signs and uploads nothing: it takes the version code that is on the internal testing track. It stops if Google is reviewing
other changes, and if a production release is unfinished. Nothing changes on Google Play until the last call, the commit. Running it
again after a lost answer does no harm.
"""
import importlib.util, os, pathlib, sys

spec = importlib.util.spec_from_file_location("play_internal", pathlib.Path(__file__).with_name("play-internal.py"))
play = importlib.util.module_from_spec(spec)
spec.loader.exec_module(play)


def codes(track, *statuses):
    return [int(c) for r in track.get("releases", []) if not statuses or r["status"] in statuses for c in r.get("versionCodes", [])]


def main(code, version):
    notes = os.environ.get("NOTES", "").strip()
    if not 0 < len(notes) <= 500:
        sys.exit(f"What's new has {len(notes)} characters. It needs 1 to 500. Nothing was changed.")
    edits = f"/androidpublisher/v3/applications/{play.PACKAGE}/edits"
    edit = f"{edits}/{play.call('POST', edits, body={})['id']}"

    def stop(reason, status=1):
        play.call("DELETE", edit)
        print(reason)
        sys.exit(status)

    tracks = {t["track"]: t for t in play.call("GET", f"{edit}/tracks").get("tracks", [])}
    live = tracks.get("production", {})
    if code in codes(live, "completed"):
        stop(f"{version} ({code}) is on the production track already.", 0)
    if unfinished := codes(live, "draft", "inProgress"):
        stop(f"::error::Production has an unfinished release ({unfinished[0]}). Look at it in Play Console first. Nothing was changed.")
    if codes(live) and code <= max(codes(live)):
        stop(f"::error::Production already has version code {max(codes(live))}, so {code} is too low. Nothing was changed.")
    if code not in [c for name in play.TRACKS for c in codes(tracks.get(name, {}), "completed")]:
        stop(f"::error::Version code {code} isn't with the internal testers. Only a version that they have can go live. Nothing was changed.")

    language = play.call("GET", f"{edit}/details").get("defaultLanguage", "en-US")
    release = {"name": version, "versionCodes": [str(code)], "status": "completed", "releaseNotes": [{"language": language, "text": notes}]}
    play.call("PUT", f"{edit}/tracks/production", body={"track": "production", "releases": [release]})
    play.call("POST", f"{edit}:commit?changesInReviewBehavior=ERROR_IF_IN_REVIEW")
    print(f"{version} ({code}) is with Google for review. It goes live for everyone by itself when Google approves it.")


if __name__ == "__main__":
    if len(sys.argv) != 3 or not sys.argv[1].isdigit():
        sys.exit(__doc__)
    main(int(sys.argv[1]), sys.argv[2])
