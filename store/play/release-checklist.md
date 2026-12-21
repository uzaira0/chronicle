# Google Play release checklist

## Release order for Android 107 and later

Play ships `openRelease`. Use [privacy.properties](privacy.properties) for the current build,
track and decision states. The [Open registry](../../app/src/open/assets/approved-module-registry.json)
lists the requested permissions and data types. At enrollment, a missing required type blocks
participation. An unavailable optional type allows enrollment without that type.

1. Confirm the version and [minimum server release](../../app/min-server-release.txt) before
   signing. Run `scripts/verify-store-readiness.sh play` and `python3 scripts/play-upload.py check <aab>`.
   These local checks do not authorize distribution.
2. Create the closed track for study accounts and record its exact name in `study_track`. In Play
   Console, remove study accounts from every Internal tester list or group, add them to the closed
   track and verify both lists before rollout. Resolve any overlap before using `upload`. The
   uploader checks the track name with Play and cannot confirm tester membership. With authorization,
   Internal testers can use the candidate server while publication decisions are pending. The uploader
   replays requests against the candidate pinned by the signed bundle.
3. Install from Internal on a test device. Run `python3 scripts/play-upload.py verify-installed --serial <serial>`
   and test enrollment, collection, upload, offline recovery and withdrawal against the candidate.
   Also verify the universal Play-signed APK via browser download, install and launch. Supply its
   verified SHA-256 and exact version to the platform's `scripts/build-selfhost-release.py`.
4. Package the server with that APK and qualify a fresh installation on empty storage. Preserve
   existing servers and backups. After authorized publication, verify the intended study server.
5. For study distribution, finish the declarations and record approval for the exact build.
   Use the uploader's `promote` command with the same AAB after authorization. It checks the approved
   version, candidate ID and registry, replays every published server from the build's minimum
   onward, and matches the version and SHA-256 held by Play. Keep the AAB and its SBOM together.

Exercise Notifications through Usage Access without granting notification-listener access.
Check App Usage, In-App Sections, System Events and Shared Device Use separately. The unlock
prompt offers **Study Participant** or **Someone Else**. Only the later daily survey adds the
two other choices. Turn off prompts with Battery enabled and verify the ongoing notification
remains. Follow both [service demonstrations](foreground-service-declaration.md).

## Historical qualification before the current local workflow

The following records through the selfhost lifecycle section describe earlier builds.
The retired Actions workflow, its switches and its pass results do not qualify this release.

### Merged source and diagnostic artifact

- [x] Participant-form/questionnaire runtime removed; enrollment monitoring is withdrawal-safe;
  upload diagnostics are consent-gated, disclosed and minimized, and follow study retention or explicit
  erasure; unsupported legacy Firebase/Crashlytics claims removed. Artifact, reviewer and
  Play-delivery checks remain gates below.
- [x] The verifier binds the AAB's embedded R8 mapping, complete delivered split set, package,
  version, RC ID, approved-registry hash, signer, permissions, components, classes, resources,
  native libraries, and prohibited strings. Artifact tests reject package replacement.
- [x] Installed verification has two explicit modes: local exact-AAB-derived splits require
  byte-identical APKs, while Play-delivered splits require the pinned Play app-signing certificate
  and identical normalized payloads. Normalization excludes only signing artifacts and retains
  runtime-relevant `META-INF`, resources, code, manifests, and native libraries.
- [ ] Build one sealed final RC only after the version/signing, policy-copy, and Play-account
  inputs are resolved. A public reviewer environment is not an Internal Testing gate.

### Submission contract and sealed-RC gate

- [x] `store/play/privacy.properties` is the accountable owner-decision manifest. It records the
  Play-account/package/signing lineage, maximum prior version code, final version, target ages,
  Data Safety, legal/retention/research classification, support identity, release stage,
  upload certificate, Play app-signing certificate, and approval identity/timestamp.
- [x] The manifest binds the exact approved-module registry, listing, Data Safety, Health Apps,
  accessibility, foreground-service, and reviewer-instruction files by SHA-256. Copy changes after
  approval fail verification until the owner reviews and rebinds them.
- [x] Technical mode truthfully permits `pending_owner_approval` so source checks can run without
  inventing owner answers. For Internal Testing, reviewer-environment status must be explicitly
  `not_required_internal_testing`; sealed mode requires every applicable approval state to be `approved`, a safe
  non-`UNSEALED` RC ID, a final `versionCode` greater than the Console maximum, both certificate
  fingerprints, target ages, and the sharing determination. A public reviewer origin becomes a gate
  only when `release_stage=play_review`.
- [x] A fully pinned AAB verification additionally requires the policy RC ID and upload-certificate
  fingerprint to equal the verifier inputs, a detached source checkout with no modified, staged, or
  untracked source inputs, and a fresh build (sealed `--skip-build` is forbidden). Its mode-0600
  receipt binds the AAB, signer, RC, registry, R8 mapping, verifier, submission manifest, source
  commit/tree, and every approved copy/declaration hash.
- [x] Play-delivered verification must use the owner-approved Play app-signing certificate—not an
  independent caller-selected signer. It requires `--skip-build` plus the initial
  `--prior-sealed-receipt`, cryptographically verifies that receipt's GitHub artifact attestation
  against the fixed `uzaira0/chronicle-platform` signer workflow and release-authority source SHA, proves the
  supplied AAB/source tree/RC/policy/mapping/registry/upload signer still match, and then records the
  installed signer, installation mode, and normalized installed-split payload manifest in the
  delivery receipt.
- [x] Root PR #177 introduced Actions sealing at `e707983723688b1fe5dd5052a09f442db1de53f2`.
  `b2dc7638` retired that workflow when the platform moved to local CI. The receipt and attestation
  steps above describe verification of the previously sealed artifacts.
- [x] `scripts/test-verify-play-submission.sh` proves an approved synthetic decision set passes and
  that pending approval, source-copy drift, false upload-diagnostic claims, and module-list drift
  fail closed.
- [ ] The current manifest deliberately remains `pending_owner_approval`; a diagnostic verification
  may pass, but a sealed verification must fail until the exact owner inputs below are supplied.

### Android and selfhost interoperability proved

- [x] A clean API 33 emulator enrolled the exact post-merge AAB-derived split set into a fresh
  synthetic participant on the HTTPS selfhost environment.
- [x] Enrollment presented exactly four required consent steps: App Usage Events, Device
  Lifecycle, Unlock User Identification, and Battery Telemetry. No audio or Health Connect step
  appeared.
- [x] Settings synchronization and the immutable collection acknowledgment completed.
- [x] Usage polling persisted and uploaded synthetic app-usage records; battery telemetry uploaded;
  the reminder worker reconciled successfully with the fixed minified DTOs.
- [x] Enabling Identify Device User started `DeviceUnlockMonitoringService`; a `USER_PRESENT`
  event opened the private prompt, and selecting the synthetic target attached the expected local
  label to subsequently uploaded usage.
- [x] Legacy/backend withdrawal compatibility changed the participant to `NOT_ENROLLED`, revoked the only active device key,
  created the immutable receipt and `WITHDRAW_AND_ERASE` deletion operation, and cleared queued
  usage.
- [x] A post-withdrawal probe produced no newly accepted usage or battery traffic, kept active keys
  at zero, and confirmed the unlock service was stopped.
- [x] The protected integration-workspace runtime receipt is
  `../build/operator-test-runs/android-selfhost/run.7JPszQ/runtime-proof-postmerge-005.json`
  (SHA-256 `2e1894114911b44be8b6e412139f0c4f0d9bd5e980ebe4e163f5c6a3334b4698`).
- [x] The final current-verifier qualification repeated exact split verification, enrollment into
  the disposable HTTPS selfhost stack, active/healthy Settings proof, and runtime egress on API 33.
  Receipt:
  `app/build/play-aab-evidence/20260822-final-current-egress-proof/runtime-egress-receipt.json`
  (SHA-256 `faccb8925358d713d23a33c1ac413dd29ab128dc4356da1282aa3e7ca8e73f1e`).
  It binds verifier SHA-256
  `8ecd9ead18a9a9aed280bcacb4564dc5ba474c8881e529a83f55b9821450b520`,
  exact origin `https://192.168.1.128:445`, 17 allowed-origin packets, 0 blocked-destination
  packets, exact origin/healthy UI state, and proven firewall/UI-dump cleanup.
- [x] Legacy/backend withdrawal then completed after relaunch reconciliation. A separate 20-second observation
  recorded 0 packets to the former study origin and 0 packets elsewhere, with firewall cleanup:
  `app/build/play-aab-evidence/20260822-post-withdrawal-no-traffic/summary.txt`
  (SHA-256 `43e5b7597bc1ee0178f7bd8bfe8be997ea18e36ee7fc4d5f2de2877cc23303ec`).

### Selfhost lifecycle proved

- [x] The simple selfhost path passed fresh install, doctor/functional smoke, update mechanics,
  backup, rollback/forward recovery, restore, teardown/recreation, restart-order checks, and
  containment/withdrawal continuity.
- [x] TDE key rotation, backend restart, backup/restore, and keyring continuity passed.
- [x] The protected integration-workspace lifecycle receipt is
  `../build/operator-test-runs/selfhost-release-smoke/run.OFCETv/result.txt`
  (SHA-256 `56e78cb22448afc07bce08d05783fe98a56570ec2108e8e5485bb675f054f2eb`).
- [x] Source configuration and a disposable local Caddy runtime historically proved an anonymous
  `/reviewer` entrypoint before dashboard authentication. This is
  compatibility evidence only: that route and any current 401 response are not Internal Testing
  gates. The Play privacy-policy URL is the BCM general privacy policy, https://www.bcm.edu/privacy (owner, 2026-11-04).
- [ ] No historically published selfhost predecessor exists. Do not claim old-binary upgrade
  compatibility until an actual released predecessor digest exists; the current proof covers the
  versioned bundle update/rollback mechanics.

## Current Play Console and approval inputs

- [x] The Google Play account/service-account access and existing `com.bcm.chronicle` package
  ownership were verified; `play_account_status` and `package_ownership_status` are approved.
- [x] `signing_lineage_status` is approved from the owner-confirmed Play app-signing certificate,
  the dedicated upload-key certificate derived outside the repository, and the matching release
  workflow configuration. The first Internal Testing upload must still confirm Play accepted that
  upload certificate; that is delivery evidence, not a prerequisite for sealing the upload itself.
- [x] `maximum_uploaded_version_code` in `privacy.properties` is the highest version code Play has
  accepted; `scripts/play-upload.py` raises it after each upload and refuses a version code at or
  below it.
- [ ] Whenever an accepted Play version first ships a `ChronicleDb` version, add that version's
  unchanged exported identity hash to `ChronicleDbMigrationTest.PUBLISHED_IDENTITY` with its Play
  version code. Run `:app:testOpenDebugUnitTest --tests '*ChronicleDbMigrationTest*'` and preserve
  already published schema files; an entity change needs a new database version and migration.
  Verify queued rows and enrollment also survive the released predecessor's in-place upgrade.
- [x] `scripts/play-upload.py upload` runs only with the hash-pinned Google client libraries in
  `scripts/play-upload.requirements.txt`, installed into a dedicated virtualenv
  (`uv pip sync --require-hashes`); it refuses before reading credentials when an installed version
  differs from the lock.
- [x] With the approved `CHRONICLE_RC_ID`, local `:app:bundleOpenRelease` records the platform,
  Android, API and models commits and the Android tree in the base manifest before signing. The build checks that the
  platform and Gradle source checkouts are clean, their commits are reachable on the respective
  `origin` repositories, and the Android, API and models checkouts match the platform gitlinks.
- [x] Before opening a Play edit, the uploader verifies the bundle and its upload certificate,
  checks the embedded pins against the Git objects and gitlinks, and replays the Open usage fixture
  from that source with the strict JSON decoder of the server pinned by the same signed platform
  commit. Keep the platform revision and its module pins available in the local Git repositories.
  The Internal track is for test devices only, which run against servers that are not published yet.
- [ ] Study phones receive a build only by `scripts/play-upload.py promote`, which puts an uploaded
  version code on the closed testing track named by `study_track` in `privacy.properties`. Promotion
  first replays every request the build sends against every published server release from its floor
  (`app/min-server-release.txt`, the oldest server release it works with) up to the newest, and
  refuses when the floor is not published or any of those releases refuses a request. It prints the
  floor: servers older than it refuse the build, and devices hold their data until those servers
  update. Google Play's rule ("Set up an open, closed, or internal test") is that an account opted
  into internal testing receives only Internal builds and testers' apps update by themselves within
  minutes, so study accounts must never be on the Internal tester list. Create the closed track and
  its tester list in the Play Console, then set `study_track`.
- [ ] Raising `app/min-server-release.txt` is an explicit edit whose commit states that every server
  known to be in use is at or above the new floor. Lowering it needs the published-release replay to
  pass from the lower release.
- [ ] Each version bump sets a `release_candidate_id` that names the new version code
  (`-v<versionCode>-`); `scripts/play-upload.py check` refuses one that does not.
- [x] `upload_certificate_sha256` records the dedicated production upload certificate and
  `play_app_signing_certificate_sha256` records Play's separate app-signing certificate
  fingerprint. The upload-key recovery credentials are stored outside the repository.
- [x] The owner selected `uzairalam998@gmail.com` as the initial store/support contact, and
  `support_identity_status=approved` records that decision. This does not approve the separate
  privacy, retention, or legal-copy gates.
- [x] Target ages (`18_and_over`), human-subjects-research Health Apps classification, and support
  identity are recorded as owner-approved decisions.
- [x] The owner selected the Play store category `Parenting`; the accountable decision manifest
  records and validates that category so it cannot drift during final sealing.
- [ ] Export the current Console Data Safety CSV to `store/play/data-safety-console.csv`.
  The sealed-submission verifier compares its deletion-request answer to the UI-tested declaration.
- [ ] Review the privacy link and policy wording displayed by the actual Play build.
- [ ] Update the Console Data Safety declaration against `data-safety.md` to include Crash logs:
  first-party app-crash, native-crash and app not responding counts with occurrence times.
  The earlier declaration omitted these reports. Reconfirm the answers against the final sealed AAB.
- [ ] Review submission, version, Data Safety, legal copy and retention wording for this build.
  Earlier approvals do not cover changed text. Record the approver and UTC time after review.
- [ ] Before a later Play review stage—not Internal Testing—deploy any required reviewer access,
  provision a durable synthetic reviewer study, and replace the reviewer-instruction marker.
- [ ] Refresh all bound hashes, set all
  remaining approval statuses plus `submission_status` to `approved`, and set
  `release_candidate_id`.
- [ ] Run `scripts/verify-store-readiness.sh play`; then build the `openRelease` AAB from a fresh
  detached checkout and run `scripts/play-upload.py check` on it. Keep `app-open-release.cdx.json`
  beside the AAB: the check refuses a bundle without the SBOM that names its SHA-256, and both are
  archived together.

## Final Play delivery and assets

- [x] Stale Health Connect screenshots were removed so they cannot be submitted accidentally.
- [x] The exact sealed version `55` AAB from GitHub Actions run `33107210111` was uploaded to
  Internal Testing without rebuilding it. Google Play returned the matching SHA-256
  `e8f613f969e146360c2d6f6ae790947d4e968d311cc4f579719831c9d644ccce`; a fresh API read-back
  confirmed completed release `2026.08.27-internal.2` containing only version code `55`.
- [ ] Record the Internal install's package, version, installer and base APK signer checked by
  `verify-installed`. Record the split paths and hashes separately for screenshots.
  Keep the original signed AAB for promotion.
- [ ] Capture the required phone, 7-inch, and 10-inch screenshots from that same delivered candidate
  and synthetic test environment, following `assets/screenshots/README.md`.
- [x] Accessibility API declaration is not applicable: the submitted `openRelease` artifact contains no
  AccessibilityService. See `accessibility-declaration.md`.
- [ ] File the specialUse foreground-service declarations and demonstration videos for both
  `DeviceUnlockMonitoringService` and `HardwareSensorService`; follow `foreground-service-declaration.md`.
  Record each Console filing date and video URL here: pending owner filing.
- [ ] Submit the declarations/listing copy and mechanically compare them with the approved registry;
  the open artifact includes both foreground services and excludes Accessibility, the notification listener,
  audio collectors and Health Connect.
- [ ] Internal test and Play pre-launch report pass with every finding triaged before rollout.

## Qualification still to run last

- [x] A diagnostic exact-AAB-derived split matrix clean-installed and cold-launched AAB
  `6fd9787dbfdb76858d7e3e786f9299d4cfd6fa6f29ea743afda1f4f161103cba` on API 23,
  26, 30, 33, 34, 35, and 36 with byte-equal pulled splits. Receipt:
  `app/build/play-aab-evidence/20260822-api-matrix/matrix-receipt.json` (SHA-256
  `e9380d7d98f1e2203418f23e7484ad498f63db0bbd5e38b5bbf4bb357d73c826`).
- [x] A later current-source GitHub matrix passed API 23, 26, 33, 34, 35, 36 and Amazon AOSP API
  25/30. The API 30 Play job lost ADB while booting a cached AOSP image and the run was cancelled;
  no Chronicle flow ran in that job. The workflow cache key is bumped so the next committed run
  downloads a fresh image. This run is infrastructure evidence only, not final sealed evidence.
- [ ] Verify API 26, 30, 33, 34, 35 and 36 using the final AAB. The current minimum is API 26.
  The API 23 run above applies only to the older build.
- [ ] Run the final sealed-artifact offline/retry, reboot, update-preservation, uninstall/reinstall,
  containment/reconnect, and recovery matrix against the authorized synthetic test environment.
- [ ] Exercise the released Android predecessor's in-place update on a test device. For the
  new server, restore a backup from the same fresh PostgreSQL 19 build into isolated storage.
- [ ] Obtain independent final source/security/data-flow, Android artifact/Play, and selfhost
  recovery reviews with no unresolved P0/P1 finding.

## Explicitly deferred

- [x] Health Connect and every nonrequired risky collector are excluded rather than left dormant.
- [ ] Verify the final Play delivery on an authorized physical test device.
- [x] Live production deployment and staged rollout are separately authorized future work, not part
  of this non-production qualification.
