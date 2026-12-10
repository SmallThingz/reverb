import contextlib
import io
from pathlib import Path
import unittest
from unittest.mock import patch

import verify_components as audit


class ComponentAuditTest(unittest.TestCase):
    def drift(self, path, edit):
        read = Path.read_bytes
        target = audit.ROOT / path

        def mutated(p):
            data = read(p)
            if p == target:
                changed = edit(data)
                self.assertNotEqual(data, changed)
                return changed
            return data

        with patch.object(Path, 'read_bytes', mutated), contextlib.redirect_stdout(io.StringIO()):
            with self.assertRaisesRegex(ValueError, 'differs from reviewed base'):
                audit.check()

    def test_action_changed_under_same_fqcn(self):
        self.drift('app/src/main/AndroidManifest.xml', lambda b: b.replace(
            b'android.intent.action.BOOT_COMPLETED', b'android.intent.action.USER_PRESENT'))

    def test_smoke_enables_production_receiver(self):
        self.drift('app/src/currentUiSmoke/AndroidManifest.xml', lambda b: b.replace(
            b'BootCompletedReceiver" android:enabled="false', b'BootCompletedReceiver" android:enabled="true'))

    def test_duplicate_fqcn_with_different_spelling(self):
        with self.assertRaisesRegex(ValueError, 'duplicate'):
            audit.inventory(f'<manifest xmlns:android="{audit.A[1:-1]}"><application>'
                            '<receiver android:name=".X"/><receiver android:name="app.smallthingz.reverb.X"/>'
                            '</application></manifest>')

    def test_same_class_drops_async_finish(self):
        self.drift('app/src/main/java/app/smallthingz/reverb/BootResumeNotification.kt',
                   lambda b: b.replace(b'finally {\n                finished()', b'finally {\n                Unit'))

    def test_supplier_redirects_stable_notification_endpoint(self):
        self.drift('native-components/app/reverb/android/route_policy.c',
                   lambda b: b.replace(b'app.smallthingz.reverb.MainActivity', b'app.smallthingz.reverb.BootResumeActivity'))

    def test_playback_request_drops_single_top(self):
        self.drift('app/src/main/java/app/smallthingz/reverb/RecordingPlaybackRequest.kt',
                   lambda b: b.replace(b' or Intent.FLAG_ACTIVITY_SINGLE_TOP', b''))

    def test_alias_is_not_its_target(self):
        rows = audit.inventory(f'<manifest xmlns:android="{audit.A[1:-1]}"><application>'
                               '<activity-alias android:name=".Alias" android:targetActivity=".Target"/>'
                               '</application></manifest>')
        self.assertEqual(set(rows), {('activity-alias', audit.APP + '.Alias')})
