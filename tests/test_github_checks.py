"""Exercise the hosted result policy without GitHub credentials or network calls."""
import contextlib
import io
import unittest
from unittest.mock import patch

import github_checks as checks


class ActionsPolicyTests(unittest.TestCase):
    def setUp(self):
        self.sha = 'e' * 40
        self.name = next(iter(checks.JOBS))
        self.run = dict(id=14, run_attempt=2, head_sha=self.sha, event='push',
                        path=f'.github/workflows/{self.name}.yml',
                        head_repository={'full_name': checks.REPO},
                        html_url=f'https://github.com/{checks.REPO}/actions/runs/14',
                        status='completed', conclusion='success')
        self.jobs = [dict(head_sha=self.sha, run_id=14, run_attempt=2, labels=['ubuntu-24.04'],
                          name=job, status='completed',
                          conclusion='success') for job in checks.JOBS[self.name]]

    def verify(self, *runs):
        def read(*args):
            self.assertEqual('git', args[0])
            self.assertIn(args[1], ('status', 'rev-parse'))
            return self.sha if args[1] == 'rev-parse' else ''

        def api(path):
            if path == f'runs?head_sha={self.sha}&per_page=100':
                return {'total_count': len(runs), 'workflow_runs': runs}
            self.assertEqual('runs/14/attempts/2/jobs?per_page=100', path)
            return {'total_count': len(self.jobs), 'jobs': self.jobs}

        with patch.object(checks, 'read', read), patch.object(checks, 'api', api), \
                contextlib.redirect_stdout(io.StringIO()):
            return checks.verify([self.name])

    def test_managed_cli_is_scoped_to_the_reader(self):
        def prepare(command):
            self.assertEqual(['gh', 'api', '--hostname', 'github.com',
                              f'repos/{checks.REPO}/actions/runs'], command)
            return ['managed-cli'], {'GH_PROMPT_DISABLED': '1'}

        with patch.object(checks.Path, 'is_dir', return_value=True), \
                patch.object(checks.runpy, 'run_path', return_value={'prepare_process': prepare}), \
                patch.object(checks.subprocess, 'check_output', return_value='{}') as child:
            self.assertEqual({}, checks.api('runs'))
        self.assertEqual((['managed-cli'],), child.call_args.args)
        self.assertEqual({'GH_PROMPT_DISABLED': '1'}, child.call_args.kwargs['env'])

    def test_every_instrumentation_job_is_required(self):
        import yaml
        self.name = "android-instrumentation-ci"
        path = f".github/workflows/{self.name}.yml"
        jobs = yaml.load((checks.ROOT / path).read_text(), Loader=yaml.BaseLoader)["jobs"]
        run = dict(self.run, path=path)
        expected = ["instrumentation", "widget-upgrade", "widget-retained", "standalone-settings"]
        self.assertEqual(set(expected), set(jobs))
        complete = [dict(self.jobs[0], name=name) for name in expected]
        self.jobs = complete
        self.assertEqual(0, self.verify(run))
        for route in expected:
            with self.subTest(route=route):
                if route.startswith("widget-"):
                    self.assertEqual(route, jobs[route]["env"]["WIDGET_ROUTE"])
                self.jobs = [job for job in complete if job["name"] != route]
                self.assertEqual(1, self.verify(run))
                self.jobs = [dict(job, conclusion="skipped") if job["name"] == route else job for job in complete]
                self.assertEqual(1, self.verify(run))

    def test_exact_attempt_only(self):
        self.assertEqual(0, self.verify(self.run))
        self.assertEqual(1, self.verify())
        for change in (dict(head_sha='f' * 40), dict(head_repository=None),
                       dict(event='pull_request'), dict(conclusion='skipped')):
            self.assertEqual(1, self.verify(dict(self.run, **change)))
        pending = dict(self.run, id=15, status='queued', conclusion=None,
                       html_url=self.run['html_url'][:-2] + '15')
        self.assertEqual(1, self.verify(pending, self.run))
        with self.assertRaises(ValueError):
            self.verify(dict(self.run, html_url='https://example.invalid'))

    def test_all_jobs_must_pass_on_the_same_sha(self):
        original = self.jobs[0]
        for change in (dict(conclusion='cancelled'), dict(status='in_progress'),
                       dict(conclusion='skipped'), dict(head_sha='f' * 40), dict(run_id=10),
                       dict(run_attempt=1), dict(labels=['self-hosted', 'ubuntu-24.04'])):
            self.jobs[0] = dict(original, **change)
            self.assertEqual(1, self.verify(self.run))
        self.jobs.pop(0)
        self.assertEqual(1, self.verify(self.run))

    def test_proposed_constraints_are_not_committed_evidence(self):
        self.name = "dependency-graph"
        self.jobs = [dict(self.jobs[0], name="graph")]
        manual = dict(self.run, path=".github/workflows/dependency-graph.yml",
                      event="workflow_dispatch", display_title="Dependency graph " + "1" * 64)
        self.assertEqual(1, self.verify(manual))
        self.assertEqual(0, self.verify(dict(manual, display_title="Dependency graph baseline")))

    def test_dirty_checkout_has_no_remote_result(self):
        with patch.object(checks, 'read', side_effect=[self.sha, ' M README.md']), \
                patch.object(checks, 'api') as api, self.assertRaises(ValueError):
            checks.verify(checks.JOBS)
        api.assert_not_called()

    def test_single_optional_dispatch_cannot_replace_the_full_matrix(self):
        self.name = "optional-tests"
        full = dict(self.run, path=".github/workflows/optional-tests.yml",
                    display_title="Optional tests (all)", head_commit={"message": "[ph-optional-all]"})
        selected = dict(full, id=15, event="workflow_dispatch", display_title="Optional tests (finance)")
        self.jobs = [dict(self.jobs[0], name=name) for name in checks.expected_jobs(self.name, full)]
        self.assertIn("Optional finance", [job["name"] for job in self.jobs])
        self.assertEqual(self.verify(full, selected), 0)
        self.jobs.pop()
        self.assertEqual(self.verify(full, selected), 1)
        self.assertEqual(self.verify(selected), 1)
        routine = dict(full, display_title="Optional tests (selectors)", head_commit={"message": "Regular push"})
        self.jobs = [dict(self.jobs[0], name="Optional selectors")]
        self.assertEqual(self.verify(routine), 0)
        self.assertEqual(self.verify(full), 1)
        with self.assertRaises(ValueError):
            checks.expected_jobs(self.name, dict(full, display_title=routine["display_title"]))

    def test_all_workflows_run_on_hosted_runners_before_and_after_integration(self):
        import yaml
        paths = list((checks.ROOT / '.github/workflows').glob('*.yml'))
        self.assertEqual(set(checks.JOBS), {p.stem for p in paths})
        for path in paths:
            workflow = yaml.load(path.read_text(), Loader=yaml.BaseLoader)
            self.assertEqual({'branches': ['main', 'task/**']}, workflow['on']['push'])
            self.assertEqual({'contents': 'read'}, workflow['permissions'])
            self.assertEqual(set(checks.JOBS[path.stem]), set(workflow['jobs']))
            for job in workflow['jobs'].values():
                self.assertEqual('ubuntu-24.04', job['runs-on'])
