<!--
Release notes for the next beta pre-release.

Before pushing to the beta branch, replace the "What's new" section below with
what changed in this build. The workflow appends the version, pre-release tag,
commit and channel automatically when it publishes the GitHub pre-release.
-->

## What's new

- Beta pre-releases now show these repository-versioned release notes instead of a generic automated message.
- Each pre-release body ends with auto-generated build metadata: app version (`1.0.<run>`), pre-release tag (`beta-build-<run>`), commit SHA and channel.
- The same notes appear in the GitHub Actions run summary for easy review.
- The APK version continues to increment automatically from the Actions run number.

## Notes

- No app behavior changed in this build; this is a release-pipeline update only.
