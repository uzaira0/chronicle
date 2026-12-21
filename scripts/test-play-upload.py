#!/usr/bin/env python3
"""Behavior checks for manifest, signing, upload and installed-binary gates."""

import contextlib
import io
import json
import os
import re
import runpy
import subprocess
import sys
import tempfile
import types
import unittest
import zipfile
from pathlib import Path
from unittest import mock


SCRIPT = Path(__file__).with_name("play-upload.py")
GATE = runpy.run_path(str(SCRIPT))
GLOBALS = GATE["check"].__globals__
REPLAY = GATE["ROOT"].parent / "tests/security/android-wire-contract.py"
SIGNER = "AB" * 32
PERMISSION = "android.permission.INTERNET"
SPECIAL_SERVICE = "com.bcm.chronicle.Monitor:fgs-specialUse"
BADGING = f"package: name='{GATE['PACKAGE']}' versionCode='70' versionName='release.70'"
PERMISSIONS = f"uses-permission: name='{PERMISSION}'\n"
XMLTREE = '''E: manifest (line=1)
  E: application (line=2)
    E: service (line=3)
      A: android:name(0x01010003)=".Monitor" (Raw: ".Monitor")
      A: android:foregroundServiceType(0x01010599)=0x40000000 (Raw: "specialUse")
      E: property (line=4)
        A: android:name(0x01010003)="nested.property"
'''
CERTIFICATE = f"Signer #1:\nCertificate #1:\n SHA256: {':'.join([SIGNER[i:i+2] for i in range(0, 64, 2)])}\n"
REGISTRY_PATH, _ = GATE["SUBMISSION"]["registry_contract"](
    GATE["SUBMISSION"]["read_properties"](GATE["ROOT"] / "store/play/privacy.properties"))
REGISTRY = GATE["ROOT"] / REGISTRY_PATH
REGISTRY_HASH = GATE["SUBMISSION"]["sha256"](REGISTRY)
CANDIDATE = "synthetic-candidate-v70-approved"
PLATFORM_COMMIT = "a" * 40
ANDROID_COMMIT = "b" * 40
ANDROID_TREE = "c" * 40
API_COMMIT = "e" * 40
MODELS_COMMIT = "f" * 40
AAB_DIGEST = "d" * 64
SOURCE_METADATA = {"platform_commit": f"sha1:{PLATFORM_COMMIT}",
                   "android_commit": f"sha1:{ANDROID_COMMIT}", "android_tree": f"sha1:{ANDROID_TREE}",
                   "api_commit": f"sha1:{API_COMMIT}", "models_commit": f"sha1:{MODELS_COMMIT}"}
XMLTREE += "".join(
    f'    E: meta-data\n      A: android:name="{name}"\n      A: android:value="{value}"\n'
    for name, key in GATE["RELEASE_METADATA"].items()
    for value in [CANDIDATE if key == "release_candidate_id" else REGISTRY_HASH]
)
JARSIGNER_SELF_SIGNED = '''jar verified, with signer errors.
Error:
This jar contains entries whose certificate chain is invalid. Reason: PKIX path building failed: sun.security.provider.certpath.SunCertPathBuilderException: unable to find valid certification path to requested target
This jar contains entries whose signer certificate is self-signed.
Warning:
This jar contains signatures that do not include a timestamp. Without a timestamp, users may not be able to validate this jar after any of the signer certificates expire (as early as 2051-08-18).
POSIX file permission and/or symlink attributes detected. These attributes are ignored when signing and are not protected by the signature.
Re-run with the -verbose and -certs options for more details.
'''

# Every AGP-built AAB: manifest written last, invisible to a streaming reader.
STREAM_ONLY = """This JAR file contains internal inconsistencies that may result in different contents when reading via JarFile and JarInputStream:
- Manifest is missing when reading via JarInputStream
- Entry base/dex/classes.dex is signed in JarFile but is not signed in JarInputStream
"""

LOCKED = dict(re.findall(r"^([A-Za-z0-9_.-]+)==([^ ;\\]+)", SCRIPT.with_name("play-upload.requirements.txt").read_text(),
                         re.MULTILINE))


def write_sbom(aab, digest=None):
    content = digest or GATE["SUBMISSION"]["sha256"](aab)
    aab.with_suffix(".cdx.json").write_text(json.dumps({
        "bomFormat": "CycloneDX",
        "metadata": {"component": {"hashes": [{"alg": "SHA-256", "content": content}]}},
        "components": [{"purl": "pkg:maven/androidx.core/core@1.0.0"}],
    }), encoding="utf-8")


class PlayUploadTests(unittest.TestCase):
    def setUp(self):
        self.properties = {
            "package_name": GATE["PACKAGE"], "version_code": "70", "version_name": "release.70",
            GATE["MAXIMUM_UPLOADED_VERSION_CODE"]: "69", "declared_permissions": PERMISSION,
            "declared_services": SPECIAL_SERVICE, "upload_certificate_sha256": SIGNER,
            "play_app_signing_certificate_sha256": SIGNER,
            "play_variant": "openRelease", "module_registry_path": REGISTRY_PATH,
            "approved_module_registry_sha256": REGISTRY_HASH, "release_candidate_id": CANDIDATE,
            GATE["UPLOADED_PLATFORM_COMMIT"]: "",
            GATE["STUDY_TRACK"]: STUDY_TRACK,
        }

    def manifest(self, permissions=PERMISSIONS):
        return {**GATE["parse_manifest"](BADGING, permissions, XMLTREE),
                "packaged_registry_sha256": REGISTRY_HASH}

    def errors(self, badging=BADGING, permissions=PERMISSIONS, xmltree=XMLTREE, certificate=CERTIFICATE):
        return GATE["compare_contract"](
            GATE["parse_manifest"](badging, permissions, xmltree),
            GATE["parse_signers"](certificate), self.properties,
        )

    def test_exact_match_passes(self):
        self.assertEqual([], self.errors())

    def test_missing_permission_fails(self):
        self.assertIn(f"missing permissions: {PERMISSION}", self.errors(permissions=""))

    def test_extra_permission_fails(self):
        extra = "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"
        self.assertIn(f"extra permissions: {extra}", self.errors(
            permissions=PERMISSIONS + f"uses-permission: name='{extra}'\n"))

    def test_extra_service_fails(self):
        xmltree = XMLTREE + '''    E: service (line=5)
      A: android:name=".Listener"
      A: android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"
'''
        self.assertIn("extra services: com.bcm.chronicle.Listener:notification_listener", self.errors(xmltree=xmltree))

    def test_unrecognized_bind_services_must_be_declared_but_job_services_are_exempt(self):
        for name in (".Vpn", "androidx.health.platform.client.impl.sdkservice.HealthDataSdkService",
                     "androidx.work.impl.foreground.SystemForegroundService"):
            with self.subTest(name=name):
                xmltree = XMLTREE + f'''    E: service (line=5)
      A: android:name="{name}"
'''
                self.assertEqual([], self.errors(xmltree=xmltree))
                self.assertEqual([], self.errors(xmltree=xmltree +
                    '      A: android:permission="android.permission.BIND_JOB_SERVICE"\n'))
                xmltree += '      A: android:permission="android.permission.BIND_VPN_SERVICE"\n'
                service = f"{GATE['PACKAGE'] + name if name.startswith('.') else name}:bind-VPN_SERVICE"
                self.assertIn(f"extra services: {service}", self.errors(xmltree=xmltree))
                original = self.properties["declared_services"]
                self.properties["declared_services"] += f",{service}"
                self.assertEqual([], self.errors(xmltree=xmltree))
                self.properties["declared_services"] = original

    def test_release_candidate_id_must_name_the_version_code(self):
        self.properties["release_candidate_id"] = "synthetic-candidate-v69-approved"
        self.assertIn("release_candidate_id must name v70", self.errors())

    def test_wrong_signer_fails(self):
        errors = self.errors(certificate=CERTIFICATE.replace("AB", "CD"))
        self.assertTrue(any("upload_certificate_sha256" in error for error in errors))

    def test_stale_version_code_fails_and_reports_both_version_mismatches(self):
        errors = self.errors(badging=BADGING.replace("versionCode='70'", "versionCode='69'"))
        self.assertIn("version_code: expected 70, actual 69", errors)
        self.assertTrue(any("must exceed" in error for error in errors))

    def test_wrong_identity_and_version_name_fail(self):
        errors = self.errors(badging=BADGING.replace(GATE["PACKAGE"], "com.example.other").replace("release.70", "other"))
        self.assertTrue(any("package_name: expected" in error for error in errors))
        self.assertIn("version_name: expected release.70, actual other", errors)

    def test_max_sdk_qualifier_is_part_of_permission_contract(self):
        permission = "com.google.android.gms.permission.ACTIVITY_RECOGNITION"
        self.properties["declared_permissions"] += f",{permission}@maxSdk=28"
        self.assertEqual([], self.errors(permissions=PERMISSIONS + f"uses-permission: name='{permission}' maxSdkVersion='28'\n"))
        errors = self.errors(permissions=PERMISSIONS + f"uses-permission: name='{permission}'\n")
        self.assertIn(f"missing permissions: {permission}@maxSdk=28", errors)
        self.assertIn(f"extra permissions: {permission}", errors)

    def test_all_foreground_service_types_and_accessibility_binding_are_checked(self):
        self.properties["declared_services"] += ",com.bcm.chronicle.Access:accessibility,com.bcm.chronicle.Access:fgs-dataSync,com.bcm.chronicle.Access:fgs-mediaPlayback"
        xmltree = XMLTREE + '''    E: service (line=5)
      A: android:name="Access"
      A: android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE"
      A: android:foregroundServiceType="dataSync|mediaPlayback"
'''
        self.assertEqual([], self.errors(xmltree=xmltree))
        self.assertIn(f"missing services: {SPECIAL_SERVICE}", self.errors(xmltree=xmltree.replace(XMLTREE, "")))

    def test_compiled_service_attributes_override_raw_labels(self):
        self.assertEqual([], self.errors(xmltree=XMLTREE.replace('(Raw: ".Monitor")', '(Raw: ".Other")')))
        errors = self.errors(xmltree=XMLTREE.replace("=0x40000000", "=0x00000001"))
        self.assertIn("extra services: com.bcm.chronicle.Monitor:fgs-dataSync", errors)
        self.assertIn(f"missing services: {SPECIAL_SERVICE}", errors)
        self.assertEqual([], self.errors(xmltree=XMLTREE.replace('(Raw: "specialUse")', '')))

    def test_unsigned_or_unparseable_manifests_fail_closed(self):
        for certificate in ("Not a signed jar file", "Signer #1:\nSHA256: AA"):
            with self.subTest(certificate=certificate), self.assertRaises(ValueError):
                GATE["parse_signers"](certificate)
        with self.assertRaises(ValueError):
            GATE["parse_manifest"]("", PERMISSIONS, XMLTREE)
        with self.assertRaises(ValueError):
            GATE["parse_manifest"](BADGING, PERMISSIONS, XMLTREE.replace("=0x40000000", "=0x01000000"))

    def test_issuer_certificate_is_not_a_second_signer_but_extra_signer_is_rejected(self):
        chain = CERTIFICATE + "Certificate #2:\nSHA256: " + "CD" * 32 + "\n"
        self.assertEqual([], self.errors(certificate=chain))
        additional_signer = CERTIFICATE.replace("Signer #1", "Signer #2").replace("AB", "CD")
        self.assertTrue(self.errors(certificate=chain + additional_signer))

    def test_aab_signers_require_strict_verification_and_only_known_warnings(self):
        cases = [
            ("jar verified.\n", 0, True),
            (JARSIGNER_SELF_SIGNED, GATE["JARSIGNER_CERTIFICATE_ERROR"], True),
            ("jar verified.\nWarning:\nThis jar contains unsigned entries which have not been integrity-checked.\n", 0, False),
            ("jar verified.\nWarning:\nThis jar contains unsigned entries which have not been integrity-checked.\n", 16, False),
            ("jar verified.\nWarning:\nSome entries are not signed.\n", 0, False),
            ("jar is unsigned.\n", 0, False),
            ("jar verified.\nWarning:\nThis jar contains entries whose signer certificate has expired.\n", 0, False),
            (JARSIGNER_SELF_SIGNED, 8, False),
            (JARSIGNER_SELF_SIGNED + STREAM_ONLY, GATE["JARSIGNER_CERTIFICATE_ERROR"], True),
            (JARSIGNER_SELF_SIGNED + STREAM_ONLY.replace("signed in JarFile but is not signed in JarInputStream",
                                                         "signed in JarInputStream but is not signed in JarFile"),
             GATE["JARSIGNER_CERTIFICATE_ERROR"], False),
            (JARSIGNER_SELF_SIGNED + STREAM_ONLY + "This jar contains unsigned entries which have not been integrity-checked.\n",
             GATE["JARSIGNER_CERTIFICATE_ERROR"], False),
        ]
        for output, status, accepted in cases:
            with self.subTest(output=output, status=status):
                def reply(*command):
                    if command[0] == "keytool":
                        return CERTIFICATE
                    if status:
                        raise subprocess.CalledProcessError(status, command, output=output)
                    return output

                runner = mock.Mock(side_effect=reply)
                aab = Path("synthetic.aab")
                with mock.patch.dict(GLOBALS, run=runner):
                    if accepted:
                        self.assertEqual({SIGNER}, GATE["signer_certificates"](aab))
                    else:
                        with self.assertRaises((ValueError, subprocess.CalledProcessError)):
                            GATE["signer_certificates"](aab)
                self.assertTrue(any(call.args[0] == "jarsigner" and "-verify" in call.args
                                    and "-strict" in call.args and str(aab) in call.args
                                    for call in runner.call_args_list))

    @contextlib.contextmanager
    def fixture(self):
        with tempfile.TemporaryDirectory(prefix="play-upload-test-") as temp:
            root = Path(temp)
            path = root / "store/play/privacy.properties"
            path.parent.mkdir(parents=True)
            path.write_text("# keep owner approval\napproved_by=synthetic-owner\n" + "".join(
                f"{key}={value}\n" for key, value in self.properties.items()), encoding="utf-8")
            registry = root / REGISTRY_PATH
            registry.parent.mkdir(parents=True)
            registry.write_bytes(REGISTRY.read_bytes())
            yield root, path

    def test_check_binds_fake_bundle_registry_and_release_metadata_before_upload(self):
        for mismatch in (None, "registry", "missing_registry", "duplicate_registry", "registry_metadata", "candidate", "missing_metadata", "duplicate_metadata", "checkout"):
            with self.subTest(mismatch=mismatch), self.fixture() as (root, _):
                aab = root / "synthetic.aab"
                with zipfile.ZipFile(aab, "w") as bundle:
                    bundle.writestr("base/manifest/AndroidManifest.xml", b"synthetic protobuf")
                    if mismatch != "missing_registry":
                        bundle.writestr(GATE["REGISTRY_ASSET"], b"obsolete registry" if mismatch == "registry" else REGISTRY.read_bytes())
                    if mismatch == "duplicate_registry":
                        with self.assertWarns(UserWarning):
                            bundle.writestr(GATE["REGISTRY_ASSET"], REGISTRY.read_bytes())
                write_sbom(aab)
                tree = XMLTREE
                if mismatch == "registry_metadata":
                    tree = tree.replace(REGISTRY_HASH, "00" * 32)
                elif mismatch == "candidate":
                    tree = tree.replace(CANDIDATE, "UNSEALED")
                elif mismatch == "missing_metadata":
                    tree = "E: manifest"
                elif mismatch == "duplicate_metadata":
                    tree += tree[tree.index("    E: meta-data"):]
                elif mismatch == "checkout":
                    (root / REGISTRY_PATH).write_bytes(b"unapproved checkout registry")
                output = io.StringIO()
                with mock.patch.dict(GLOBALS, sdk_tool=mock.Mock(return_value="aapt2"),
                                     run=mock.Mock(side_effect=[BADGING, PERMISSIONS, tree]),
                                     signer_certificates=mock.Mock(return_value={SIGNER})), \
                     mock.patch.dict(GATE["SUBMISSION"], verify=mock.Mock()), contextlib.redirect_stdout(output):
                    if mismatch is None:
                        GATE["check"](aab, root)
                    else:
                        with self.assertRaises(SystemExit) as failure:
                            GATE["check"](aab, root)
                        self.assertEqual(1, failure.exception.code)
                        self.assertRegex(output.getvalue(), "registr(y|ies)|metadata|candidate")

    def test_check_reports_manifest_signer_and_sealed_contract_failures_together(self):
        manifest = self.manifest(permissions="")
        with self.fixture() as (root, _):
            aab = root / "synthetic.aab"
            aab.write_bytes(b"synthetic bundle")
            output = io.StringIO()
            with mock.patch.dict(GLOBALS, bundle_manifest=mock.Mock(return_value=manifest),
                                 signer_certificates=mock.Mock(return_value={"CD" * 32})), \
                 mock.patch.dict(GATE["SUBMISSION"], verify=mock.Mock(side_effect=SystemExit("unsealed"))), \
                 contextlib.redirect_stdout(output), self.assertRaises(SystemExit) as failure:
                GATE["check"](aab, root)
            self.assertEqual(1, failure.exception.code)
            self.assertIn("missing permissions", output.getvalue())
            self.assertIn("upload_certificate_sha256", output.getvalue())
            self.assertIn("submission: unsealed", output.getvalue())

    def test_check_success_requires_sealed_verification_and_prints_bundle_digest(self):
        self.properties[GATE["STUDY_TRACK"]] = ""
        with self.fixture() as (root, _):
            aab = root / "synthetic.aab"
            aab.write_bytes(b"synthetic bundle")
            write_sbom(aab)
            output = io.StringIO()
            sealed = mock.Mock()
            with mock.patch.dict(GLOBALS, bundle_manifest=mock.Mock(return_value=self.manifest()),
                                 signer_certificates=mock.Mock(return_value={SIGNER})), \
                 mock.patch.dict(GATE["SUBMISSION"], verify=sealed), contextlib.redirect_stdout(output):
                _, digest, _ = GATE["check"](aab, root)
            sealed.assert_called_once_with(root)
            self.assertIn(f"AAB sha256: {digest}", output.getvalue())

    def test_check_refuses_any_privacy_properties_change_during_verification(self):
        for changed in (b"# changed approval\n", None):
            with self.subTest(changed=changed), self.fixture() as (root, path):
                aab = root / "synthetic.aab"
                aab.write_bytes(b"synthetic bundle")
                original = path.read_bytes()

                def verify(*args, **kwargs):
                    if changed is None:
                        path.unlink()
                    else:
                        path.write_bytes(original + changed)

                output = io.StringIO()
                with mock.patch.dict(GLOBALS, bundle_manifest=mock.Mock(return_value=self.manifest()),
                                     signer_certificates=mock.Mock(return_value={SIGNER})), \
                     mock.patch.dict(GATE["SUBMISSION"], verify=verify), \
                     contextlib.redirect_stdout(output), self.assertRaises(SystemExit) as failure:
                    GATE["check"](aab, root)
                self.assertEqual(1, failure.exception.code)
                self.assertIn("privacy.properties changed during verification", output.getvalue())

    def test_check_parses_the_initial_bytes_even_if_live_properties_change_before_parsing(self):
        with self.fixture() as (root, path):
            aab = root / "synthetic.aab"
            aab.write_bytes(b"synthetic bundle")
            write_sbom(aab)
            original = path.read_bytes()
            read_properties = GATE["SUBMISSION"]["read_properties"]

            def read_snapshot(snapshot_path):
                path.write_bytes(original.replace(b"version_code=70", b"version_code=71"))
                try:
                    return read_properties(snapshot_path)
                finally:
                    path.write_bytes(original)

            with mock.patch.dict(GLOBALS, bundle_manifest=mock.Mock(return_value=self.manifest()),
                                 signer_certificates=mock.Mock(return_value={SIGNER})), \
                 mock.patch.dict(GATE["SUBMISSION"], read_properties=read_snapshot, verify=mock.Mock()), \
                 contextlib.redirect_stdout(io.StringIO()):
                properties, _, _ = GATE["check"](aab, root)
            self.assertEqual("70", properties["version_code"])

    def test_check_requires_the_sbom_bound_to_the_exact_bundle(self):
        for sbom in ("missing", "other_bundle"):
            with self.subTest(sbom=sbom), self.fixture() as (root, _):
                aab = root / "synthetic.aab"
                aab.write_bytes(b"synthetic bundle")
                if sbom == "other_bundle":
                    write_sbom(aab, digest="00" * 32)
                output = io.StringIO()
                with mock.patch.dict(GLOBALS, bundle_manifest=mock.Mock(return_value=self.manifest()),
                                     signer_certificates=mock.Mock(return_value={SIGNER})), \
                     mock.patch.dict(GATE["SUBMISSION"], verify=mock.Mock()), \
                     contextlib.redirect_stdout(output), self.assertRaises(SystemExit):
                    GATE["check"](aab, root)
                self.assertIn("SBOM synthetic.cdx.json", output.getvalue())

    def test_feature_module_permissions_are_also_compared(self):
        extra = "android.permission.RECORD_AUDIO"
        with self.fixture() as (root, _):
            aab = root / "feature.aab"
            with zipfile.ZipFile(aab, "w") as bundle:
                for module in ("base", "feature"):
                    bundle.writestr(f"{module}/manifest/AndroidManifest.xml", b"synthetic protobuf")
                bundle.writestr(GATE["REGISTRY_ASSET"], REGISTRY.read_bytes())
            replies = [BADGING, PERMISSIONS, XMLTREE, BADGING,
                       f"uses-permission: name='{extra}'", "E: manifest"]
            with mock.patch.dict(GLOBALS, run=mock.Mock(side_effect=replies), sdk_tool=mock.Mock(return_value="aapt2")):
                manifest = GATE["bundle_manifest"](aab)
            self.assertIn(f"extra permissions: {extra}", GATE["compare_contract"](manifest, {SIGNER}, self.properties))

    def test_base_manifest_carries_bundle_source_metadata(self):
        source_xml = XMLTREE + "".join(
            f'    E: meta-data\n      A: android:name="com.bcm.chronicle.{key.upper()}"\n'
            f'      A: android:value="{value}"\n'
            for key, value in SOURCE_METADATA.items()
        )
        metadata = GATE["parse_manifest"](BADGING, PERMISSIONS, source_xml)["metadata"]
        self.assertEqual(SOURCE_METADATA, {key: metadata.get(key) for key in SOURCE_METADATA})

    def test_duplicate_base_manifests_are_rejected(self):
        with self.fixture() as (root, _):
            aab = root / "duplicate.aab"
            with zipfile.ZipFile(aab, "w") as bundle:
                bundle.writestr("base/manifest/AndroidManifest.xml", b"first manifest")
                with self.assertWarns(UserWarning):
                    bundle.writestr("base/manifest/AndroidManifest.xml", b"second manifest")
            with mock.patch.dict(GLOBALS, sdk_tool=mock.Mock(return_value="aapt2")), \
                 self.assertRaisesRegex(ValueError, "duplicate manifests"):
                GATE["bundle_manifest"](aab)

    def test_upload_refuses_before_importing_google_or_reading_credentials(self):
        with mock.patch.dict(GLOBALS, check=mock.Mock(side_effect=SystemExit(1))), \
             mock.patch.dict(sys.modules, {"google": None, "googleapiclient": None}), \
             self.assertRaises(SystemExit):
            GATE["upload"](Path("unused-service-account.json"), Path("bad.aab"))

    def test_upload_refuses_when_its_pinned_server_rejects_a_separated_upload(self):
        failure = subprocess.CalledProcessError(1, str(REPLAY), stderr="REFUSED in-app-sections")
        with mock.patch.dict(GLOBALS, check=mock.Mock(return_value=(self.properties, AAB_DIGEST, SOURCE_METADATA))), \
             mock.patch.object(subprocess, "run", side_effect=failure) as replay, \
             mock.patch.dict(sys.modules, {"google": None, "googleapiclient": None}), \
             self.assertRaises(subprocess.CalledProcessError):
            GATE["upload"](Path("unused-service-account.json"), Path("checked.aab"))
        replay.assert_called_once_with([
            sys.executable, "-B", str(REPLAY),
            "--client-revision", PLATFORM_COMMIT, "--server-revision", PLATFORM_COMMIT,
            "--android-revision", ANDROID_COMMIT, "--android-tree", ANDROID_TREE,
            "--api-revision", API_COMMIT, "--models-revision", MODELS_COMMIT,
        ], check=True)

    def test_candidate_replay_refuses_a_usage_only_checkout(self):
        with tempfile.TemporaryDirectory() as directory, mock.patch.object(subprocess, "run") as replay:
            platform = Path(directory)
            legacy = platform / "tests/security/android-usage-wire-contract.py"
            legacy.parent.mkdir(parents=True)
            legacy.touch()
            with mock.patch.dict(GLOBALS, ROOT=platform / "chronicle"), self.assertRaisesRegex(ValueError, "request replay"):
                GATE["check_candidate_upload_contract"](SOURCE_METADATA)
            replay.assert_not_called()

    def test_candidate_replay_requires_source_commits(self):
        with mock.patch.object(subprocess, "run") as replay:
            for key in SOURCE_METADATA:
                for bad_value in (None, "sha1:main", "UNSEALED", "sha1:" + "0" * 39):
                    with self.subTest(key=key, value=bad_value), self.assertRaisesRegex(ValueError, key):
                        GATE["check_candidate_upload_contract"]({**SOURCE_METADATA, key: bad_value})
            replay.assert_not_called()

    def test_upload_refuses_bundle_replaced_during_candidate_replay(self):
        with self.fixture() as (root, _):
            aab = root / "checked.aab"
            aab.write_bytes(b"original AAB")
            digest = GATE["SUBMISSION"]["sha256"](aab)
            with mock.patch.dict(GLOBALS, check=mock.Mock(return_value=(self.properties, digest, SOURCE_METADATA)),
                                 check_candidate_upload_contract=lambda _: aab.write_bytes(b"other AAB"),
                                 require_locked_client_libraries=mock.Mock(side_effect=AssertionError("reached Google client"))), \
                 self.assertRaisesRegex(ValueError, "AAB changed"):
                GATE["upload"](Path("unused-service-account.json"), aab)

    def test_internal_upload_requires_a_separate_study_track_before_replay(self):
        for name in ("", "Internal", "production", "beta"):
            policy = {**self.properties, GATE["STUDY_TRACK"]: name}
            with self.subTest(name=name), mock.patch.dict(
                GLOBALS, check=mock.Mock(return_value=(policy, AAB_DIGEST, SOURCE_METADATA)),
                check_candidate_upload_contract=mock.Mock(side_effect=AssertionError("replayed")),
            ), self.assertRaisesRegex(ValueError, GATE["STUDY_TRACK"]):
                GATE["upload"](Path("unused-service-account.json"), Path("checked.aab"))

    def test_upload_checks_server_digest_version_and_completed_receipt_before_recording(self):
        for outcome in ("wrong_track", "digest_mismatch", "version_mismatch", "incomplete", "wrong_receipt_version", "completed"):
            with self.subTest(outcome=outcome), self.fixture() as (root, path):
                original = path.read_text()
                if outcome == "completed":
                    original = original.replace(f"version_name={self.properties['version_name']}", "version_name=unchecked")
                    path.write_text(original)
                edits = mock.MagicMock()
                edits.insert.return_value.execute.side_effect = [{"id": "upload-edit"}, {"id": "receipt-edit"}]
                edits.bundles.return_value.upload.return_value.execute.return_value = {
                    "versionCode": 71 if outcome == "version_mismatch" else 70,
                    "sha256": "bad" if outcome == "digest_mismatch" else "verified-digest",
                }
                edits.tracks.return_value.get.return_value.execute.side_effect = [
                    {"track": "internal" if outcome == "wrong_track" else STUDY_TRACK},
                    {"releases": [{"status": GATE["COMPLETED"] if outcome in ("completed", "wrong_receipt_version") else "draft",
                                   "versionCodes": ["71" if outcome == "wrong_receipt_version" else "70"]}]},
                ]
                oauth = types.ModuleType("google.oauth2")
                oauth.service_account = mock.MagicMock()
                discovery = types.ModuleType("googleapiclient.discovery")
                discovery.build = mock.Mock(return_value=mock.Mock(edits=mock.Mock(return_value=edits)))
                http = types.ModuleType("googleapiclient.http")
                http.MediaFileUpload = mock.Mock()
                modules = {"google": types.ModuleType("google"), "google.oauth2": oauth,
                           "googleapiclient": types.ModuleType("googleapiclient"),
                           "googleapiclient.discovery": discovery, "googleapiclient.http": http}
                with mock.patch.dict(sys.modules, modules), mock.patch.dict(
                    GLOBALS, ROOT=root, check=mock.Mock(return_value=(self.properties, "verified-digest", SOURCE_METADATA)),
                    installed_version=LOCKED.get, check_candidate_upload_contract=mock.Mock(),
                ), mock.patch.dict(GATE["SUBMISSION"], sha256=mock.Mock(return_value="verified-digest")), \
                     contextlib.redirect_stdout(io.StringIO()):
                    if outcome == "completed":
                        GATE["upload"](Path("unused-service-account.json"), root / "checked.aab")
                    else:
                        with self.assertRaises(ValueError):
                            GATE["upload"](Path("unused-service-account.json"), root / "checked.aab")
                self.assertEqual(mock.call(packageName=GATE["PACKAGE"], editId="upload-edit", track=STUDY_TRACK),
                                 edits.tracks.return_value.get.call_args_list[0])
                if outcome == "wrong_track":
                    edits.bundles.return_value.upload.assert_not_called()
                    edits.delete.assert_called_once_with(packageName=GATE["PACKAGE"], editId="upload-edit")
                if outcome in ("wrong_track", "digest_mismatch", "version_mismatch"):
                    edits.commit.assert_not_called()
                    edits.tracks.return_value.update.assert_not_called()
                else:
                    self.assertEqual("ERROR_IF_IN_REVIEW", edits.commit.call_args.kwargs["changesInReviewBehavior"])
                    release = edits.tracks.return_value.update.call_args.kwargs["body"]["releases"][0]
                    self.assertEqual(self.properties["version_name"], release["name"])
                    self.assertEqual(GATE["COMPLETED"], release["status"])
                # A completed upload records the build and the platform commit it was made from.
                expected = original.replace(f"{GATE['MAXIMUM_UPLOADED_VERSION_CODE']}=69",
                                            f"{GATE['MAXIMUM_UPLOADED_VERSION_CODE']}=70").replace(
                    f"{GATE['UPLOADED_PLATFORM_COMMIT']}=",
                    f"{GATE['UPLOADED_PLATFORM_COMMIT']}={PLATFORM_COMMIT}") if outcome == "completed" else original
                self.assertEqual(expected, path.read_text())

    def test_upload_refuses_client_libraries_that_differ_from_the_lock_before_reading_credentials(self):
        oauth = types.ModuleType("google.oauth2")
        oauth.service_account = mock.MagicMock()
        modules = {"google": types.ModuleType("google"), "google.oauth2": oauth}
        drifted = dict(LOCKED, **{"google-auth": "2.0.0"})
        missing = {name: version for name, version in LOCKED.items() if name != "google-api-python-client"}
        for label, installed, message in (
            ("drifted", drifted, "google-auth: installed 2.0.0, locked 2.62.0"),
            ("missing", missing, "google-api-python-client: not installed, locked 2.201.0"),
        ):
            with self.subTest(label), mock.patch.dict(sys.modules, modules), mock.patch.dict(
                GLOBALS, check=mock.Mock(return_value=(self.properties, "verified-digest", SOURCE_METADATA)), installed_version=installed.get,
                check_candidate_upload_contract=mock.Mock(),
            ), mock.patch.dict(GATE["SUBMISSION"], sha256=mock.Mock(return_value="verified-digest")):
                with self.assertRaises(ValueError) as refused:
                    GATE["upload"](Path("unused-service-account.json"), Path("checked.aab"))
                self.assertIn(message, str(refused.exception))
                oauth.service_account.Credentials.from_service_account_file.assert_not_called()

    def test_active_marker_pins_are_required_and_inactive_pins_may_be_absent(self):
        from packaging.markers import default_environment
        absent = {name: version for name, version in LOCKED.items() if name != "pycparser"}
        environment = default_environment()
        with mock.patch.dict(GLOBALS, installed_version=absent.get), \
             mock.patch('packaging.markers.default_environment', return_value={**environment, 'platform_python_implementation': 'CPython'}), \
             self.assertRaises(ValueError):
            GATE["require_locked_client_libraries"]()
        with mock.patch.dict(GLOBALS, installed_version=absent.get), \
             mock.patch('packaging.markers.default_environment', return_value={**environment, 'platform_python_implementation': 'PyPy'}):
            GATE["require_locked_client_libraries"]()
        with mock.patch.dict(GLOBALS, installed_version=dict(LOCKED, pycparser="1.0").get), \
             self.assertRaises(ValueError):
            GATE["require_locked_client_libraries"]()

    def test_the_upload_lock_is_hash_pinned_and_matches_its_inputs(self):
        lock = SCRIPT.with_name("play-upload.requirements.txt").read_text()
        requirements = [line for line in lock.splitlines() if re.match(r"^[A-Za-z0-9]", line)]
        self.assertTrue(requirements)
        for line in requirements:
            self.assertRegex(line, r"^[A-Za-z0-9_.-]+==[^ ;]+( ;[^\\]+)? \\$", line)
        blocks = re.split(r"\n(?=[A-Za-z0-9])", lock.split("\n", 1)[1] if lock.startswith("#") else lock)
        for block in blocks:
            if re.match(r"^[A-Za-z0-9]", block):
                self.assertIn("--hash=sha256:", block, block.splitlines()[0])
        inputs = SCRIPT.with_name("play-upload.requirements.in").read_text()
        for name, version in re.findall(r"^([A-Za-z0-9_.-]+)==(\S+)$", inputs, re.MULTILINE):
            self.assertEqual(version, LOCKED[name])
        self.assertTrue({"google-auth", "google-api-python-client"} <= set(LOCKED))

    def test_record_uploaded_version_preserves_other_properties_and_never_lowers_the_ceiling(self):
        with self.fixture() as (_, path):
            key = GATE["MAXIMUM_UPLOADED_VERSION_CODE"]
            original = path.read_text().replace(f"{key}=69", f"  {key} =72")
            path.write_text(original)
            GATE["record_uploaded_version"](path, 70, PLATFORM_COMMIT)
            # An older build is not the one on the track, so neither its version nor its commit is recorded.
            self.assertEqual(original.replace(f"  {key} =72", f"{key}=72"), path.read_text())

    def test_installed_binary_requires_play_installer_version_and_app_signing_certificate(self):
        for exact in (True, False):
            with self.subTest(exact=exact), self.fixture() as (root, _):
                replies = [f"versionCode={70 if exact else 69} minSdk=26\ninitiatingPackageName={GATE['PLAY_INSTALLER']}",
                           f"package:{GATE['PACKAGE']} installer={GATE['PLAY_INSTALLER'] if exact else 'com.android.shell'}\n",
                           "package:/data/app/chronicle/base.apk\n", "pulled"]
                output = io.StringIO()
                with mock.patch.dict(GLOBALS, ROOT=root, run=mock.Mock(side_effect=replies),
                                     signer_certificates=mock.Mock(return_value={SIGNER if exact else "CD" * 32})), \
                     mock.patch.object(GATE["shutil"], "which", return_value="adb"), \
                     contextlib.redirect_stdout(output):
                    if exact:
                        GATE["verify_installed"]("synthetic-device")
                    else:
                        with self.assertRaises(SystemExit):
                            GATE["verify_installed"]("synthetic-device")
                if not exact:
                    for mismatch in ("installed version_code", "installed installer", "play_app_signing_certificate_sha256"):
                        self.assertIn(mismatch, output.getvalue())

    def test_installed_play_label_requires_known_play_initiator(self):
        for initiator in (None, "com.android.shell", "null", GATE["PLAY_INSTALLER"]):
            with self.subTest(initiator=initiator), self.fixture() as (root, _):
                package_info = "versionCode=70 minSdk=26\n"
                if initiator is not None:
                    package_info += f"initiatingPackageName={initiator}\n"
                replies = [package_info, f"package:{GATE['PACKAGE']} installer={GATE['PLAY_INSTALLER']}\n",
                           "package:/data/app/chronicle/base.apk\n", "pulled"]
                output = io.StringIO()
                with mock.patch.dict(GLOBALS, ROOT=root, run=mock.Mock(side_effect=replies),
                                     signer_certificates=mock.Mock(return_value={SIGNER})), \
                     mock.patch.object(GATE["shutil"], "which", return_value="adb"), \
                     contextlib.redirect_stdout(output):
                    if initiator == GATE["PLAY_INSTALLER"]:
                        GATE["verify_installed"]("synthetic-device")
                    else:
                        with self.assertRaises(SystemExit):
                            GATE["verify_installed"]("synthetic-device")
                        self.assertIn("installed initiatingPackageName", output.getvalue())

    def test_bundle_with_the_v69_battery_permission_is_rejected(self):
        extra = "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"
        with self.fixture() as (root, _):
            bundle = root / "legacy-permission.aab"
            bundle.write_bytes(b"synthetic bundle")
            write_sbom(bundle)
            manifest = self.manifest(PERMISSIONS + f"uses-permission: name='{extra}'\n")
            output = io.StringIO()
            with mock.patch.dict(GLOBALS, bundle_manifest=mock.Mock(return_value=manifest),
                                 signer_certificates=mock.Mock(return_value={SIGNER})), \
                 mock.patch.dict(GATE["SUBMISSION"], verify=mock.Mock()), \
                 contextlib.redirect_stdout(output), self.assertRaises(SystemExit) as failure:
                GATE["check"](bundle, root)
            self.assertEqual(1, failure.exception.code)
            self.assertIn(f"extra permissions: {extra}", output.getvalue())


class LocalBundleSourceTests(unittest.TestCase):
    def git(self, repo, *args):
        return subprocess.check_output(["git", "-C", repo, *args], text=True, timeout=20).strip()

    @contextlib.contextmanager
    def checkouts(self):
        with tempfile.TemporaryDirectory() as work:
            work = Path(work)
            platform = work / "platform"
            modules = ("chronicle", "chronicle-api", "chronicle-models")
            for path in (platform, *(platform / module for module in modules)):
                path.mkdir()
                self.git(path, "init", "-q", "--initial-branch=main")
                self.git(path, "config", "user.email", "fixture@example.org")
                self.git(path, "config", "user.name", "Fixture")
                self.git(path, "config", "commit.gpgSign", "false")
                name = "chronicle-platform" if path == platform else path.name
                bare = work / f"{name}.git"
                self.git(work, "init", "-q", "--bare", "--initial-branch=main", bare)
                url = f"https://github.com/uzaira0/{name}.git"
                self.git(path, "remote", "add", "origin", url)
                self.git(path, "config", f"url.{bare.as_uri()}.insteadOf", url)
                self.git(path, "commit", "-qm", "Initial", "--allow-empty")
            for module in modules:
                self.git(platform, "update-index", "--add", "--cacheinfo",
                         f"160000,{self.git(platform / module, 'rev-parse', 'HEAD')},{module}")
            self.git(platform, "commit", "-qm", "Pin modules")
            for path in (platform, *(platform / module for module in modules)):
                self.git(path, "push", "-q", "origin", "main")
            yield platform

    def source(self, platform, models=None, api_models=None):
        verifier = SCRIPT.with_name("play-bundle-source.py")
        return subprocess.run([sys.executable, "-B", verifier, platform / "chronicle", platform / "chronicle-api",
                               models or platform / "chronicle-models"], text=True, capture_output=True, timeout=30,
                              check=False, env={**os.environ, "CHRONICLE_MODELS_DIR": str(api_models or ""),
                                                "GIT_CONFIG_NOSYSTEM": "1"})

    def test_direct_build_rejects_a_dirty_platform_or_module(self):
        with self.checkouts() as platform:
            for path in (platform, platform / "chronicle", platform / "chronicle-api", platform / "chronicle-models"):
                with self.subTest(path=path.name):
                    changed = path / "extra.txt"
                    changed.write_text("untracked source")
                    try:
                        result = self.source(platform)
                        self.assertNotEqual(0, result.returncode)
                        self.assertIn(f"{path.name} checkout is dirty", result.stderr)
                    finally:
                        changed.unlink()

    def test_direct_build_rejects_a_different_gradle_source_checkout(self):
        with self.checkouts() as platform:
            other = platform.parent / "different-models"
            self.git(platform, "clone", "-q", platform / "chronicle-models", other)
            self.git(other, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.org",
                     "-c", "commit.gpgSign=false", "commit", "-qm", "Different", "--allow-empty")
            result = self.source(platform, models=other)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("chronicle-models Gradle checkout differs from the platform gitlink", result.stderr)
            result = self.source(platform, api_models=other)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("chronicle-api models checkout differs from the platform gitlink", result.stderr)

    def test_direct_build_rejects_unpushed_source(self):
        with self.checkouts() as platform:
            models = platform / "chronicle-models"
            self.git(models, "commit", "-qm", "Unpushed", "--allow-empty")
            self.git(platform, "add", "chronicle-models")
            self.git(platform, "commit", "-qm", "Pin unpushed models")
            self.git(platform, "push", "-q", "origin", "main")
            result = self.source(platform)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("chronicle-models commit is not reachable on origin", result.stderr)

    def test_direct_build_accepts_clean_reachable_sources(self):
        with self.checkouts() as platform:
            result = self.source(platform)
            self.assertEqual(0, result.returncode, result.stderr)
            android = platform / "chronicle"
            self.assertEqual({"platform_commit": self.git(platform, "rev-parse", "HEAD"),
                              "android_commit": self.git(android, "rev-parse", "HEAD"),
                              "android_tree": self.git(android, "rev-parse", "HEAD^{tree}"),
                              "api_commit": self.git(platform / "chronicle-api", "rev-parse", "HEAD"),
                              "models_commit": self.git(platform / "chronicle-models", "rev-parse", "HEAD")}, json.loads(result.stdout))

    def test_upload_refuses_when_embedded_pins_disagree_with_replay_before_credentials(self):
        client_source = runpy.run_path(str(REPLAY))["client_source"]
        run_command = subprocess.run
        with self.checkouts() as platform:
            clean_pins = {key: "sha1:" + value for key, value in json.loads(self.source(platform).stdout).items()}

            def replay(command, **kwargs):
                if str(REPLAY) not in command:
                    return run_command(command, **kwargs)
                revisions = [command[command.index(option) + 1] for option in
                             ("--client-revision", "--android-revision", "--android-tree", "--api-revision", "--models-revision")]
                client_source(platform, *revisions)

            for key, name in (("android_commit", "Android"), ("api_commit", "chronicle-api"), ("models_commit", "chronicle-models")):
                pins = {**clean_pins, key: SOURCE_METADATA[key]}
                with self.subTest(key=key), mock.patch.dict(
                    GLOBALS, check=mock.Mock(return_value=({GATE["STUDY_TRACK"]: STUDY_TRACK}, AAB_DIGEST, pins)),
                    require_locked_client_libraries=mock.Mock(side_effect=AssertionError("reached Google client")),
                ), mock.patch.object(subprocess, "run", side_effect=replay), \
                     self.assertRaisesRegex(ValueError, f"{name} source commit .*differs from platform gitlink"):
                    GATE["upload"](Path("unused-service-account.json"), Path("same-version.aab"))


STUDY_TRACK = "study-phones"
FLOOR = "2026.12.12"


class StudyTrackPromotionTests(unittest.TestCase):
    """Study phones get a build only by promotion, and only when published servers take everything it sends."""

    def setUp(self):
        policy = GATE["SUBMISSION"]
        self.properties = {
            **policy["read_properties"](GATE["ROOT"] / "store/play/privacy.properties"),
            **dict.fromkeys(policy["APPROVAL_STATUSES"], policy["APPROVED"]),
            "approved_by": "synthetic-reviewer", "approved_at_utc": "2026-12-01T00:00:00Z",
            "release_stage": "internal_testing",
            "version_code": "70", "version_name": "release.70", "release_candidate_id": CANDIDATE,
            "package_name": GATE["PACKAGE"], "upload_certificate_sha256": SIGNER,
            GATE["MAXIMUM_UPLOADED_VERSION_CODE"]: "70", GATE["UPLOADED_PLATFORM_COMMIT"]: PLATFORM_COMMIT,
            GATE["STUDY_TRACK"]: STUDY_TRACK, GATE["STUDY_TRACK_VERSION_CODE"]: "",
            GATE["STUDY_TRACK_PLATFORM_COMMIT"]: "", GATE["STUDY_TRACK_MIN_SERVER_RELEASE"]: "",
        }
        self.manifest = {"package_name": GATE["PACKAGE"], "version_code": 70, "version_name": "release.70",
                         "packaged_registry_sha256": REGISTRY_HASH,
                         "metadata": dict(SOURCE_METADATA, release_candidate_id=CANDIDATE,
                                          approved_module_registry_sha256=REGISTRY_HASH)}

    @contextlib.contextmanager
    def platform(self, **changed):
        """A platform checkout with the Android repository's Play record in it and the real replay script beside it."""
        with tempfile.TemporaryDirectory(prefix="play-promote-test-") as temp:
            root = Path(temp) / "chronicle"
            path = root / "store/play/privacy.properties"
            path.parent.mkdir(parents=True)
            path.write_text("".join(f"{key}={value}\n" for key, value in {**self.properties, **changed}.items()), encoding="utf-8")
            policy = GATE["SUBMISSION"]
            for relative in policy["SOURCE_HASHES"].values():
                (root / relative).parent.mkdir(parents=True, exist_ok=True)
                (root / relative).symlink_to(GATE["ROOT"] / relative)
            (path.parent / "data-safety-console.csv").write_text(
                f"{policy['DATA_SAFETY_QUESTION_COLUMN']},{policy['DATA_SAFETY_RESPONSE_COLUMN']}\n"
                f"{policy['DATA_SAFETY_DELETION_QUESTION']},{self.properties['deletion_request_supported']}\n")
            (Path(temp) / "tests/security").mkdir(parents=True)
            (Path(temp) / "tests/security" / REPLAY.name).symlink_to(REPLAY)
            aab = root / "uploaded.aab"
            aab.write_bytes(b"the bundle that was uploaded")
            yield root, path, aab

    def google(self, digest, held=70, receipt=70):
        edits = mock.MagicMock()
        edits.insert.return_value.execute.side_effect = [{"id": "promote-edit"}, {"id": "receipt-edit"}]
        edits.bundles.return_value.list.return_value.execute.return_value = {
            "bundles": [{"versionCode": 69, "sha256": "older"}, {"versionCode": held, "sha256": digest}]}
        edits.tracks.return_value.get.return_value.execute.return_value = {
            "releases": [{"status": GATE["COMPLETED"], "versionCodes": [str(receipt)]}]}
        oauth = types.ModuleType("google.oauth2")
        oauth.service_account = mock.MagicMock()
        discovery = types.ModuleType("googleapiclient.discovery")
        discovery.build = mock.Mock(return_value=mock.Mock(edits=mock.Mock(return_value=edits)))
        modules = {"google": types.ModuleType("google"), "google.oauth2": oauth,
                   "googleapiclient": types.ModuleType("googleapiclient"), "googleapiclient.discovery": discovery}
        return edits, oauth, modules

    @contextlib.contextmanager
    def catalog(self, published, refusing=(), floor=FLOOR):
        """The platform repository's own replay, run in this process over a release catalog and servers of the
        test's choosing. `candidate` is the server the build's own platform commit pins; it always accepts."""
        # run_path returns a copy; the functions read the dictionary they were defined in.
        replay = runpy.run_path(str(REPLAY))["check"].__globals__
        replayed = []

        def checkout(repo, revision, destination, modules):
            fixture = destination / "chronicle" / replay["FIXTURE_TEST"]
            fixture.parent.mkdir(parents=True)
            fixture.touch()
            (destination / "chronicle" / replay["FLOOR_FILE"]).write_text(floor + "\n", encoding="utf-8")

        def replay_server(repo, label, revision, directory, fixtures, replies):
            replayed.append(label)
            return label not in refusing

        def run(command, **kwargs):
            self.assertEqual([sys.executable, "-B"], command[:2])
            self.assertEqual(REPLAY.name, Path(command[2]).name)
            with mock.patch.object(sys, "argv", command[2:]):
                replay["main"]()

        fakes = dict(git=lambda *_: "/platform/.git", client_source=lambda repo, platform, android, *_: (platform, android),
                     checkout=checkout, published_releases=lambda: list(published), published_revision=lambda tag: "9" * 40,
                     write_requests=lambda client, fixtures: True, replay_server=replay_server, android_test=mock.Mock())
        with mock.patch.dict(replay, fakes), mock.patch.object(subprocess, "run", side_effect=run):
            yield replayed

    def promote(self, root, aab, modules=None, floor=FLOOR, **patched):
        patches = {"ROOT": root, "bundle_manifest": mock.Mock(return_value=self.manifest),
                   "signer_certificates": mock.Mock(return_value={SIGNER}), "run": mock.Mock(return_value=floor + "\n"),
                   "installed_version": LOCKED.get, **patched}
        unreachable = {"google": None, "googleapiclient": None}
        with mock.patch.dict(GLOBALS, patches), mock.patch.dict(sys.modules, modules or unreachable), \
             contextlib.redirect_stdout(io.StringIO()) as output:
            GATE["promote"](Path("unused-service-account.json"), aab)
        return output.getvalue()

    def test_only_internal_testing_allows_pending_decisions(self):
        policy = GATE["SUBMISSION"]
        for key in policy["APPROVAL_STATUSES"]:
            with self.subTest(key=key), self.platform(**{key: policy["PENDING"]}) as (root, _, aab):
                policy["verify"](root)
                with self.assertRaisesRegex(SystemExit, key):
                    self.promote(root, aab, bundle_manifest=mock.Mock(side_effect=AssertionError("read the bundle")))

    def test_promotion_requires_approval_for_the_uploaded_candidate(self):
        for change in ({"version_code": "71"}, {"version_name": "another"}, {"release_candidate_id": "other-v70-id"}):
            with self.subTest(change=change), self.platform(**change) as (root, _, aab):
                replay = mock.Mock(side_effect=AssertionError("replayed"))
                with self.assertRaisesRegex(ValueError, next(iter(change))):
                    self.promote(root, aab, check_published_release_contract=replay)
        with self.platform() as (root, _, aab):
            self.manifest["packaged_registry_sha256"] = None
            with self.assertRaisesRegex(ValueError, "registry"):
                self.promote(root, aab, check_published_release_contract=mock.Mock(side_effect=AssertionError("replayed")))

    def test_play_review_and_study_distribution_require_recorded_approval(self):
        policy = GATE["SUBMISSION"]
        for key in ("approved_by", "approved_at_utc"):
            with self.subTest(key=key), self.platform(**{key: ""}) as (root, _, aab), \
                 self.assertRaisesRegex(SystemExit, key):
                self.promote(root, aab)
        with self.platform(release_stage="play_review", submission_status=policy["PENDING"]) as (root, _, _), \
             mock.patch.dict(policy["verify"].__globals__, _verify_reviewer_environment=mock.Mock()), \
             self.assertRaisesRegex(SystemExit, "submission_status"):
            policy["verify"](root)

    def test_promotion_rechecks_approval_after_replay(self):
        with self.platform() as (root, path, aab):
            def revoke(_):
                path.write_text(path.read_text().replace("submission_status=approved",
                                                         "submission_status=pending_owner_approval"))

            with self.assertRaisesRegex(SystemExit, "submission_status"):
                self.promote(root, aab, check_published_release_contract=revoke)

    def test_promotion_is_refused_when_a_published_release_rejects_the_build_its_own_server_accepts(self):
        for label, published, refusing, floor, message, expected in (
            ("newest published refuses", ["2026.12.7", "2026.12.12", "2026.12.19"], {"2026.12.19"}, "2026.12.12",
             "These servers refuse requests of this Android build: 2026.12.19", ["2026.12.12", "2026.12.19"]),
            ("the floor itself refuses", ["2026.12.7", "2026.12.12"], {"2026.12.12"}, "2026.12.12",
             "These servers refuse requests of this Android build: 2026.12.12", ["2026.12.12"]),
            ("the floor is not published", ["2026.12.7", "2026.12.12"], (), "2026.12.19",
             "2026.12.19 is not published", []),
        ):
            with self.subTest(label), self.platform() as (root, path, aab), \
                 self.catalog(published, refusing, floor) as replayed:
                original = path.read_text()
                with self.assertRaisesRegex(ValueError, re.escape(message)):
                    self.promote(root, aab, floor=floor,
                                 require_locked_client_libraries=mock.Mock(side_effect=AssertionError("reached Google client")))
                # Only published releases from the floor up were asked; the build's own pinned server was not.
                self.assertEqual(expected, replayed)
                self.assertEqual(original, path.read_text())

    def test_promotion_refuses_a_version_code_that_was_never_uploaded_to_internal(self):
        with self.platform(**{GATE["MAXIMUM_UPLOADED_VERSION_CODE"]: "69"}) as (root, path, aab):
            replay = mock.Mock()
            with self.assertRaisesRegex(ValueError, "versionCode 70 was never uploaded to the internal track"):
                self.promote(root, aab, check_published_release_contract=replay)
            replay.assert_not_called()
        for label, held in (("Play holds no such version", 71), ("Play holds other bytes under that version", 70)):
            with self.subTest(label), self.platform() as (root, path, aab):
                original = path.read_text()
                digest = GATE["SUBMISSION"]["sha256"](aab) if held == 71 else "other-bytes"
                edits, _, modules = self.google(digest, held=held)
                with self.assertRaisesRegex(ValueError, "never uploaded to the internal track"):
                    self.promote(root, aab, modules, check_published_release_contract=mock.Mock())
                edits.tracks.return_value.update.assert_not_called()
                edits.commit.assert_not_called()
                edits.delete.assert_called_once_with(packageName=GATE["PACKAGE"], editId="promote-edit")
                self.assertEqual(original, path.read_text())

    def test_promotion_puts_the_uploaded_build_on_the_study_track_and_records_the_server_it_needs(self):
        with self.platform() as (root, path, aab), self.catalog(["2026.12.7", "2026.12.12", "2026.12.19"]) as replayed:
            original = path.read_text()
            edits, _, modules = self.google(GATE["SUBMISSION"]["sha256"](aab))
            output = self.promote(root, aab, modules)
            self.assertEqual(["2026.12.12", "2026.12.19"], replayed)
            update = edits.tracks.return_value.update.call_args.kwargs
            self.assertEqual(STUDY_TRACK, update["track"])
            self.assertEqual({"track": STUDY_TRACK, "releases": [
                {"name": "release.70", "versionCodes": ["70"], "status": GATE["COMPLETED"]}]}, update["body"])
            # No bundle is uploaded again, and a review in progress is never cancelled.
            edits.bundles.return_value.upload.assert_not_called()
            self.assertEqual("ERROR_IF_IN_REVIEW", edits.commit.call_args.kwargs["changesInReviewBehavior"])
            expected = original
            for key, value in ((GATE["STUDY_TRACK_VERSION_CODE"], "70"), (GATE["STUDY_TRACK_PLATFORM_COMMIT"], PLATFORM_COMMIT),
                               (GATE["STUDY_TRACK_MIN_SERVER_RELEASE"], FLOOR)):
                expected = expected.replace(f"{key}=\n", f"{key}={value}\n")
            self.assertEqual(expected, path.read_text())
            self.assertIn(f"Record Play {STUDY_TRACK} release 70, needs server {FLOOR}", output)
            self.assertIn(f"need server release {FLOOR} or newer", output)

    def test_promotion_needs_a_committed_receipt_before_it_records(self):
        with self.platform() as (root, path, aab):
            original = path.read_text()
            edits, _, modules = self.google(GATE["SUBMISSION"]["sha256"](aab), receipt=69)
            with self.assertRaisesRegex(ValueError, "absent from completed releases on " + STUDY_TRACK):
                self.promote(root, aab, modules, check_published_release_contract=mock.Mock())
            self.assertEqual(original, path.read_text())

    def test_promotion_needs_a_named_closed_track_and_a_build_with_a_server_floor(self):
        for track in ("", "internal", "production", "beta"):
            with self.subTest(track=track), self.platform(**{GATE["STUDY_TRACK"]: track}) as (root, _, aab), \
                 self.assertRaisesRegex(ValueError, GATE["STUDY_TRACK"]):
                self.promote(root, aab, bundle_manifest=mock.Mock(side_effect=AssertionError("read the bundle")))
        with self.platform() as (root, _, aab), self.assertRaisesRegex(ValueError, "names no oldest server release"):
            self.promote(root, aab, floor="", check_published_release_contract=mock.Mock(side_effect=AssertionError("replayed")))
        with self.platform() as (root, _, aab), self.assertRaisesRegex(ValueError, "not signed with the upload certificate"):
            self.promote(root, aab, signer_certificates=mock.Mock(return_value={"CD" * 32}))

    def test_the_committed_record_has_every_key_a_promotion_writes_and_no_track_by_default(self):
        properties = GATE["SUBMISSION"]["read_properties"](GATE["ROOT"] / "store/play/privacy.properties")
        for key in ("UPLOADED_PLATFORM_COMMIT", "STUDY_TRACK", "STUDY_TRACK_VERSION_CODE", "STUDY_TRACK_PLATFORM_COMMIT",
                    "STUDY_TRACK_MIN_SERVER_RELEASE"):
            self.assertIn(GATE[key], properties)
        if not properties[GATE["STUDY_TRACK_VERSION_CODE"]]:
            # Until a build has been promoted there is nothing on the study track to describe.
            self.assertEqual("", properties[GATE["STUDY_TRACK_PLATFORM_COMMIT"]])
            self.assertEqual("", properties[GATE["STUDY_TRACK_MIN_SERVER_RELEASE"]])
        self.assertNotIn(properties[GATE["STUDY_TRACK"]].lower(), GATE["NOT_A_STUDY_TRACK"])


if __name__ == "__main__":
    unittest.main()
