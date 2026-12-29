#!/usr/bin/env python3
"""Signs a release bundle and puts it on Google Play's internal testing track. Used by .github/workflows/play-internal.yml.

    play-internal.py sign BUNDLE           needs ANDROID_KEYSTORE_BASE64 and ANDROID_KEYSTORE_PASSWORD
    play-internal.py upload BUNDLE CODE    needs PLAY_TOKEN, a Google access token for the Play Developer API. NOTES: what's new.
                                           NAME: what Play Console calls it, like 1.2 (1)
    play-internal.py try BUNDLE CODE       the same checks, but it uploads and changes nothing

It never touches another track, and it stops if Google is reviewing other changes, because publishing would cancel that review.
Nothing changes on Google Play until the last call, the commit.
"""
import base64, http.client, json, os, pathlib, subprocess, sys, tempfile, urllib.error, urllib.request

PACKAGE = "com.picad.netssh"
ALIAS = "upload"
TRACKS = ("internal", "qa")   # Google uses both names for the internal testing track
API = os.environ.get("PLAY_API", "https://androidpublisher.googleapis.com")


def sign(bundle):
    store, password = os.environ.get("ANDROID_KEYSTORE_BASE64", ""), os.environ.get("ANDROID_KEYSTORE_PASSWORD", "")
    if not store or not password:
        sys.exit("The upload key is not set up in the play-testing environment.")
    with tempfile.TemporaryDirectory() as folder:   # readable by this user only, deleted at the end
        key = pathlib.Path(folder, "upload.jks")
        key.write_bytes(base64.b64decode("".join(store.split()), validate=True))
        env = {k: v for k, v in os.environ.items() if k != "ANDROID_KEYSTORE_BASE64"}
        run = subprocess.run(["jarsigner", "-keystore", str(key), "-storepass:env", "ANDROID_KEYSTORE_PASSWORD",
                              "-keypass:env", "ANDROID_KEYSTORE_PASSWORD", bundle, ALIAS], env=env, capture_output=True, text=True)
    if run.returncode:
        sys.exit("Signing failed: " + run.stdout.strip()[-500:])
    check = subprocess.run(["jarsigner", "-verify", bundle], capture_output=True, text=True)
    if check.returncode or "jar verified" not in check.stdout:
        sys.exit("The signed bundle didn't pass the check.")
    print("Signed with the upload key.")


def call(method, path, body=None, data=None, timeout=60):
    headers = {"Authorization": "Bearer " + os.environ["PLAY_TOKEN"]}
    if data is not None:
        headers["Content-Type"] = "application/octet-stream"
    elif body is not None:
        data, headers["Content-Type"] = json.dumps(body).encode(), "application/json"
    elif method == "POST":
        data = b""
    request = urllib.request.Request(API + path, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as answer:
            return json.loads(answer.read() or b"{}")
    except urllib.error.HTTPError as error:
        text = error.read().decode(errors="replace")
        try:
            text = json.loads(text)["error"]["message"]
        except (ValueError, KeyError, TypeError):
            text = text[:500]
        sys.exit(f"Google Play answered {error.code}: {text}")
    except (OSError, http.client.HTTPException) as error:   # no answer, or a lost connection
        sys.exit(f"Google Play didn't answer ({type(error).__name__}). Run the failed job again: it looks first whether the upload arrived.")


def upload(bundle, code, really=True):
    notes = os.environ.get("NOTES", "").strip()
    if len(notes) > 500:
        sys.exit(f"What's new has {len(notes)} characters. Google Play takes 500. Nothing was changed.")
    edits = f"/androidpublisher/v3/applications/{PACKAGE}/edits"
    edit = f"{edits}/{call('POST', edits, body={})['id']}"

    tracks = {t["track"]: t for t in call("GET", f"{edit}/tracks").get("tracks", [])}
    track = next((name for name in TRACKS if name in tracks), TRACKS[0])
    if really and int(os.environ.get("GITHUB_RUN_ATTEMPT") or 1) > 1 and \
            any(str(code) in r.get("versionCodes", []) for r in tracks.get(track, {}).get("releases", [])):
        call("DELETE", edit)
        print(f"Version code {code} is on the internal testing track already, from the first try.")
        return
    used = [int(c) for t in tracks.values() for r in t.get("releases", []) for c in r.get("versionCodes", [])]
    used += [b["versionCode"] for b in call("GET", f"{edit}/bundles").get("bundles", [])]
    if used and code <= max(used):
        sys.exit(f"Google Play already has version code {max(used)}, so {code} is too low. Nothing was changed.")
    if not really:
        call("DELETE", edit)
        print(f"Google Play would take version code {code}. Highest so far: {max(used, default=0)}. Nothing was uploaded or changed.")
        return

    sent = call("POST", f"/upload{edit}/bundles?uploadType=media", data=pathlib.Path(bundle).read_bytes(), timeout=600)
    if sent["versionCode"] != code:
        sys.exit(f"The bundle has version code {sent['versionCode']}, not {code}. Nothing was changed.")
    release = {"name": os.environ["NAME"], "versionCodes": [str(code)], "status": "completed"}   # Play Console shows the name, users don't see it
    if notes:
        release["releaseNotes"] = [{"language": call("GET", f"{edit}/details").get("defaultLanguage", "en-US"), "text": notes}]
    call("PUT", f"{edit}/tracks/{track}", body={"track": track, "releases": [release]})
    call("POST", f"{edit}:commit?changesInReviewBehavior=ERROR_IF_IN_REVIEW")
    print(f"{os.environ['NAME']}, version code {code}, is on the internal testing track.")


if __name__ == "__main__":
    if sys.argv[1:2] == ["sign"] and len(sys.argv) == 3:
        sign(sys.argv[2])
    elif sys.argv[1:2] in (["upload"], ["try"]) and len(sys.argv) == 4:
        upload(sys.argv[2], int(sys.argv[3]), really=sys.argv[1] == "upload")
    else:
        sys.exit(__doc__)
