import unittest
from unittest.mock import patch

from scripts.changesets import check_pr, prepare


class ChangesetsTest(unittest.TestCase):
    log = '# RunMeet 更新日志\n\n## 1.2.3\n\n- 上一版。\n'
    patch = {'.changeset/a.md': 'patch\n\n修复入会失败。'}

    def test_highest_bump_once_and_preserve_history(self):
        changes = dict(self.patch)
        for bump, expected in [('patch', '1.2.4'), ('minor', '1.3.0'), ('major', '2.0.0')]:
            changes[f'{bump}.md'] = f'{bump}\n\n{bump} 内容。'
            version, log = prepare('1.2.3', self.log, changes)
            self.assertEqual(version, expected)
            self.assertTrue(log.endswith('## 1.2.3\n\n- 上一版。\n'))
            self.assertEqual(log.count('修复入会失败。'), 1)
            self.assertEqual(prepare(version, log, {}), (version, log))

    def test_invalid_fragment_or_android_version_collision(self):
        for text in ['minor', 'fix\n\n说明', 'patch\n\n', 'major\n\n说明\n## 1.0.0']:
            with self.assertRaises(ValueError):
                prepare('1.2.3', self.log, {'test.md': text})
        for version in ['1.02.3', '1.2.999', '2100.0.0']:
            with self.assertRaises(ValueError):
                prepare(version, self.log.replace('1.2.3', version), self.patch)

    def test_version_pr_cannot_change_notes_or_bundle_code(self):
        version, log = prepare('1.2.3', self.log, self.patch)
        files = 'VERSION\nCHANGELOG.md\n.changeset/a.md'
        for diff, body in [(files, log + 'extra'), (files + '\nserver/main.go', log)]:
            with patch('scripts.changesets.git', side_effect=[
                '1.2.3', diff, '.changeset/a.md', self.patch['.changeset/a.md'], self.log
            ]), self.assertRaises(ValueError):
                check_pr('base', version, body, {})
