# Publishing GKD-XA on GitHub

## Prepare the source PR

Choose an unused version above the target channel and a versionCode above both
channels and all published releases. Update the application build file and the
first versioned section of `CHANGELOG.md`. Do not promote either channel yet.
Run the following with the proposed tag and a fresh copy of `main`:

```sh
python3 -B scripts/release_metadata.py validate --tag "$TAG" --require-unpromoted
python3 -B scripts/release_metadata.py validate-live --tag "$TAG" --live-root "$MAIN_COPY" --check-published --repo "$GH_REPO"
./gradlew --dependency-verification=strict verifyReleaseDependencyVersions
```

Review changes to `gradle/verification-metadata.xml` against the upstream
artifacts. The tag must point to the reviewed commit on `main`. The build
job tests and builds without release credentials; the `android-release`
job signs the prebuilt APK without running Gradle. Local checks do not verify the published APK.

The original `v1.2.7` predates release manifests and is missing from the
channel history. Its APK has versionCode 101, verified against the binary
manifest, the official certificate and the [tagged source](https://github.com/84593320z/GKD-XA/blob/34762d5fec1521b469999336198148e31d43b5de/app/build.gradle.kts).
Only the exact original GitHub release, asset and SHA-256 are recognized.
Other unrecorded tags without metadata or mismatched assets must stop publication.

## Verify assets and promote a channel

Check the public release, tag commit, package, version, signing certificate,
APK digest and size, R8 mapping and channel attachment against the release
manifest. Verify the latest pointer for a stable release. Never replace an
already published APK. After an interrupted run, inspect the release state
before retrying. Rerunning a published tag verifies and backfills metadata
without rebuilding or signing it again.

Use the workflow's `release-metadata-stable` or `release-metadata-beta` branch
for a separate PR to `main`. If Actions cannot create PRs, a maintainer should
verify the pushed branch and open that PR without changing repository permissions.
Rerun the failed publication job to reconcile the existing PR. Confirm that
only the intended channel changed and the other channel is unmodified.

Recheck the highest currently published beta immediately before merging a
beta PR: a stale proposal can be merged after a newer beta is published but before
the workflow updates the branch. Apply the same check to stable releases.
Review the exact head SHA and CI results; required PR status checks are not claimed to have run
merely because automation pushed a branch. After merging, read the channel
file back from `main` and check it against the downloaded APK.
