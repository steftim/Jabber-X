# Releases

GitHub Actions builds the app and publishes two APKs in Releases: `arm64-v8a` for Android 13 and newer, and `lollipop-armeabi-v7a` for Android 5 and newer, which also runs on most arm64 devices with older Android.

- `build.yml` runs on every push to `jabberx` and on pull requests: tests of the core, a check that it works on Android 5, and compilation of the app. No APK is built.
- `release.yml` runs on a tag like `v0.1.0`: the same checks, unsigned APKs, then signing and a release with the APKs, their SHA-256 and the list of commits since the previous version. Versions `0.x` are marked as pre-releases.

The build never sees the signing key: a separate job, which runs no code of the build, signs the finished APKs.

## Once: the signing key

1. Create the key in a normal terminal, in a folder outside the repository:

   ```
   docker build -t jabberx-build ci
   ci/new-key.sh
   ```

2. Keep a copy of the folder `~/jabberx-release-key` and the password in a safe place. **Without them no update can be installed over the released app.**
3. On GitHub open Settings → Secrets and variables → Actions → New repository secret and add:
   - `SIGNING_KEYSTORE`: the contents of `SIGNING_KEYSTORE.txt`;
   - `SIGNING_PASSWORD`: the password.

## Optional: news in an XMPP room

After a release is published, `ci/announce.py` enters a room, posts the version, the list of changes and the link, and leaves. It needs an account of its own, an unencrypted room where this account may write, and three more secrets:

- `XMPP_JID`: the address of the account, like `bot@example.org`;
- `XMPP_PASSWORD`: its password;
- `XMPP_ROOM`: the address of the room, like `news@conference.example.org`.

The server has to be reachable from the internet and have a valid certificate. Without the secrets nothing is posted. If posting fails, the release stays published, and the reason is in the log of the job `announce`, which can be restarted alone.

## Each release

```
git tag -s v0.1.0 -m "JabberX 0.1.0"
git push origin v0.1.0
```

The tag has to be on the `jabberx` branch, and minor and patch numbers go up to 99. The version of the app comes from the tag.

If a run fails, fix the cause and restart it on the Actions page. If the code has to change, use the next version number.

## Local builds

Local builds are signed with the debug key of the machine, so Android does not install them over a release or the other way round.
`ci/build.sh` repeats the build of the server; it rewrites `local.properties`, so run it in a separate clone.
