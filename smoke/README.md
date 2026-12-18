# Packaged RSS smoke test

Run from the repository root on Linux with Corretto 11 (see `.tool-versions`), sbt, Bash, coreutils and `dpkg-deb` (from `dpkg`). If you are building the package rather than downloading the `target/podcasts-rss_1.0_all.deb` file from the workflow's release bundle, install `fakeroot` as well.

```sh
./scripts/test-smoke.sh                           # Build fresh
./scripts/test-smoke.sh "/path/to/candidate.deb"   # Replay without rebuilding
```

Both the wrapper and CI's `./smoke/run` accept paths relative to the caller and paths containing spaces. The runner bounds sbt and the harness to nine minutes, with a 15-second grace period. The smoke uses `dpkg-deb -x` and runs the extracted executable at `usr/share/podcasts-rss/bin/podcasts-rss`. It does not use the installed `/usr/bin/podcasts-rss` link, the systemd unit, or `sbt run`. The launcher starts Play in production mode with its packaged configuration and real application loader. The harness starts the process in a fresh working directory with an isolated home, and sets `http.address`, `http.port`, and `capi.baseUrl`. All three listeners use `127.0.0.1` and per-run ports.

The runner supplies dummy CAPI and Fastly values so the app does not look them up in Secrets Manager. The real Play signing-secret supplier uses dummy AWS credentials, an explicit `eu-west-1` region and the loopback `AWS_ENDPOINT_URL`. The SSM stub accepts only `AmazonSSM.GetParameters` with decryption for `/ANY/content-api/podcasts-rss/play-secret`. Its AWS JSON reply has one version-1 `SecureString` with a fixed synthetic value. The runner checks that the packaged process made the read. No AWS auth, Docker, or installed service is required.

The CAPI stub accepts a first-page GET for `technology/series/blackbox` with the dummy API key, Thrift format, and the options that request main-block audio and the composer code. Field order does not matter, and page size may be omitted or set to a positive integer. It encodes [`itunes-capi-episode-number.json`](../test/resources/itunes-capi-episode-number.json) as compact Thrift, with pagination metadata normalized to a single page. Unlike the sparse Science Weekly fixture, this response includes the main-block audio element the renderer needs as well as the audio asset. After `/healthcheck` is ready, the smoke requests `/technology/series/blackbox/podcast.xml` once, without following redirects. It requires HTTP 200 and checks that the Black Box episode “Shut it down” has both GUID `65f976f48f08225b69fa0b47` and enclosure `https://flex.acast.com/audio.guim.co.uk/2024/03/20-72360-BB_ep6_shut.mp3` on the same RSS item. It does not fetch the audio.

## When it fails

- **Package extraction:** Check the candidate path and executable launcher with `dpkg-deb -c /path/to/package.deb`.
- **Dependency setup or application startup:** Check the setup message or the app log tail and stub counts. A missing or rejected SSM request points to a change in startup wiring or the SDK request. The readiness deadline is 60 seconds.
- **Feed assertion:** Check the response excerpt, app log, and CAPI stub counts. A ready app that returns the wrong item, enclosure or status still fails; the feed is not retried.

Re-run the same command against the same `.deb` to reproduce. To check the negative path locally, temporarily change `ExpectedEnclosure` in [`Feed.scala`](src/main/scala/smoke/Feed.scala) and re-run without rebuilding the package. The runner stops the app and the stubs and deletes extracted files and logs when it exits normally or reports a failure.

This covers the packaged Play startup, the signing-parameter read and CAPI-to-RSS rendering. It does not cover `.deb` installation or maintainer scripts, systemd, EC2, IAM and secret rotation, live CAPI, deployed routing or DNS. Those belong in deployed CODE checks.

## Release gate and hosted verification

The build checks the smoke harness tests and formatting, smoke tests the candidate `.deb`, and verifies that the package and both CDK templates are present and nonempty before uploading one bundle per attempt. Riff-Raff downloads that bundle by the build's artifact ID. The archive keeps `target/` and `cdk/cdk.out/` relative to the checkout. Pull requests never publish.

To verify the gate on GitHub Actions without publishing a release, use a non-publishing validation repository and replace the Riff-Raff action with a harmless step that checks the three downloaded paths. Leave the job's dependencies and eligibility condition intact:

| Run | Expected job outcomes |
| --- | --- |
| Pull request | The build passes, including the harness and packaged smoke; Riff-Raff is skipped. |
| Eligible push or manual run | The build passes; the harmless publication step runs and finds the `.deb` and both templates. |
| Eligible run with a wrong `ExpectedEnclosure` | Readiness passes but the feed assertion fails; the build skips upload and Riff-Raff is skipped. |
| Eligible run with a failing harness unit test or formatting check | The build skips the packaged smoke and upload; Riff-Raff is skipped. |
| Full rerun and failed-job rerun | Check the artifact IDs in the upload and download logs. Riff-Raff must use the recorded build output. If the build reruns, its attempt-qualified upload must not collide. If the build is reused, rerun within the seven-day artifact retention window. |
