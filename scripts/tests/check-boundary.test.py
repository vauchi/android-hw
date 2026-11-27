#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the hardware boundary check through its command-line contract."""

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


CHECK = Path(__file__).resolve().parents[1] / "check-boundary.py"


class HardwareBoundaryTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)

    def source(self, relative, text):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        return path

    def run_check(self):
        return subprocess.run(
            [sys.executable, str(CHECK), str(self.root)],
            capture_output=True, text=True, check=False,
        )

    def assert_result(self, code, stdout="", stderr=""):
        result = self.run_check()
        self.assertEqual((code, stdout, stderr), (result.returncode, result.stdout, result.stderr))

    def test_native_and_contract_imports_are_allowed_in_main_and_debug(self):
        self.source("src/main/kotlin/Port.kt", """
import android.bluetooth.BluetoothGatt
import androidx.camera.core.ImageProxy
import androidx.fragment.app.FragmentActivity
import app.vauchi.contract.Command
import app.vauchi.hardware.camera.CameraPort
""")
        self.source("src/debug/kotlin/Probe.kt", "import app.vauchi.hardware.AndroidHardwareExecutor\n")
        self.source("src/test/kotlin/Fixture.kt", "import app.vauchi.AppViewModel\n")
        self.assert_result(0, stdout="Hardware boundary checked: 2 production source(s)\n")

    def test_compose_core_display_and_application_imports_are_rejected(self):
        for imported in [
            "androidx.compose.runtime.Composable",
            "org.jetbrains.compose.resources.StringResource",
            "uniffi.vauchi_platform.VauchiPlatform",
            "app.vauchi.viewmodel.CoreAppViewModel",
            "app.vauchi.display.AndroidDisplayExecutor",
            "app.vauchi.ui.presentation.PresentationHost",
            "app.vauchi.contractual.AppState",
        ]:
            with self.subTest(imported=imported):
                self.source("src/main/kotlin/Port.kt", f"import {imported} as Imported\n")
                self.assert_result(1, stderr=f"src/main/kotlin/Port.kt: forbidden hardware import {imported}\n")

    def test_debug_host_cannot_import_an_application_viewmodel(self):
        self.source("src/main/kotlin/Port.kt", "package app.vauchi.hardware\n")
        self.source("src/debug/kotlin/Probe.kt", "import app.vauchi.MainViewModel\n")
        self.assert_result(1, stderr="src/debug/kotlin/Probe.kt: forbidden hardware import app.vauchi.MainViewModel\n")

    def test_java_static_imports_have_the_same_boundary(self):
        self.source("src/main/java/Port.java", "import static app.vauchi.MainViewModel.instance;\n")
        self.assert_result(1, stderr="src/main/java/Port.java: forbidden hardware import app.vauchi.MainViewModel.instance\n")

    def test_tests_alone_cannot_make_missing_production_sources_pass(self):
        self.source("src/test/kotlin/PortTest.kt", "package app.vauchi.hardware\n")
        self.assert_result(2, stderr="no main Kotlin or Java sources in hardware input\n")

    def test_debug_sources_alone_cannot_make_missing_main_sources_pass(self):
        self.source("src/debug/kotlin/Probe.kt", "package app.vauchi.hardware.probe\n")
        self.assert_result(2, stderr="no main Kotlin or Java sources in hardware input\n")

    def test_missing_input_fails_closed(self):
        self.assert_result(2, stderr="no main Kotlin or Java sources in hardware input\n")

    def test_unreadable_source_fails_instead_of_reporting_a_clean_scan(self):
        self.source("src/main/kotlin/Port.kt", "package app.vauchi.hardware\n")
        self.source("src/debug/kotlin/Probe.kt", "").write_bytes(b"\xff")
        self.assert_result(2, stderr="could not inspect complete hardware input\n")

    def test_linked_source_directory_cannot_hide_an_application_import(self):
        self.source("src/main/kotlin/Port.kt", "package app.vauchi.hardware\n")
        self.source("linked/Forbidden.kt", "import app.vauchi.MainViewModel\n")
        (self.root / "src/main/kotlin/linked").symlink_to(self.root / "linked", target_is_directory=True)
        self.assert_result(2, stderr="could not inspect complete hardware input\n")

    def test_linked_source_root_is_rejected_instead_of_partially_scanned(self):
        self.source("linked/main/kotlin/Port.kt", "package app.vauchi.hardware\n")
        (self.root / "src").symlink_to(self.root / "linked", target_is_directory=True)
        self.assert_result(2, stderr="could not inspect complete hardware input\n")


if __name__ == "__main__":
    unittest.main()
