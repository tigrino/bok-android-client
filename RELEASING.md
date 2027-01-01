# How a release is made

The app is published as a signed APK on GitHub. F-Droid is planned. It would rebuild the tagged commit and compare the
result with the published file, so everything here already keeps builds identical.

## Version numbers

- **MAJOR.MINOR** is that of the Bok release that the app belongs to. Such a release of the app follows one of Bok, and the submodule
  `bok` is at its tag.
- **PATCH** counts the corrections of the app. It is independent of the patches of Bok, and the submodule can be at any published
  commit that belongs to the same MAJOR.MINOR.
- `versionCode` increases by one with each release, whatever the version is.

## Before

You need what `README.md` lists under Building, and for the signature in `~/.gradle/gradle.properties`:

```properties
tigrKeystoreFile=/path/to/release.jks
tigrKeystorePassword=...
tigrKeyPassword=...
```

The key has the alias `bok`. Keystore and passwords are never committed. **Whoever loses them cannot publish updates any more.** Without the keystore,
the build gives an unsigned file, as it does for everybody else.

## Steps

1. **Bok.** Move the submodule to the release: `git -C bok checkout vX.Y.0`. Its commit must be public.
2. **Version.** Change `versionCode` and `versionName` in `app/build.gradle.kts`. Both must stay literals, because F-Droid reads them from the text.
   `versionName` is the tag without `v`.
3. **Texts.** Write `fastlane/metadata/android/en-US/changelogs/VERSIONCODE.txt`, at most 500 characters. Public texts name no details of test devices or networks.
4. **Tests.** Everything under Building and testing in `README.md` must pass, `test/device/run.py` with `--all --reboot`. The tests with
   the library need the output of `test/device/make-network` in `/data/local/tmp/bok-library-test`.
5. **Commit** and push. Look at `git diff` for private details before.
6. **Identical builds.** Build the commit in two clones in different directories and compare. For the second one, `GRADLE_USER_HOME`, `GOMODCACHE` and
   `GOCACHE` must be empty directories. Otherwise a missing entry in `gradle/verification-metadata.xml` is not noticed, and nobody else can build the app:

   ```sh
   gradle clean assembleRelease -PtigrKeystoreFile=/nonexistent
   sha256sum app/build/outputs/apk/release/bok-X.Y.Z-release-unsigned.apk
   ```

7. **Signed build**, only when the owner has asked for it:

   ```sh
   gradle --no-configuration-cache clean assembleRelease
   apksigner verify --print-certs app/build/outputs/apk/release/bok-X.Y.Z-release.apk
   ```

   There must be exactly one signer, with the fingerprint in `README.md`. Without the signature, the content must be equal to that of the
   unsigned file.
8. **Try the signed file** on a device: install it, join a network, connect, and install it over the previous release.
9. **Publish**, only after the approval of the owner:

   ```sh
   git tag -a vX.Y.Z -m "Bok for Android X.Y.Z"
   git push origin vX.Y.Z
   gh release create vX.Y.Z bok-X.Y.Z-release.apk SHA256SUMS --verify-tag --title "Bok for Android X.Y.Z" --notes-file NOTES
   ```

   Then download the file again and compare its checksum. A published tag or file is never replaced: a mistake gets the next version.

The configuration cache is off for the signed build, because it would store the passwords on the disk. Delete `.gradle` and `build` afterwards,
since Gradle's records of the build can contain them, too.
