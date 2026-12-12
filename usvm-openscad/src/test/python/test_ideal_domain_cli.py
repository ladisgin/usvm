"""Exercise the ideal-only domain result through the installed CLI."""
import json
import math
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class IdealDomainCliTest(unittest.TestCase):
    def execute(self, source, *, boxes=64, query=None, domain=None):
        with tempfile.TemporaryDirectory() as work:
            model = Path(work) / 'test.scad'
            model.write_text('r=1;\n' + source)
            # These are adjacent binary64 inputs; both must be accounted for.
            values = {'r': {'real': domain or [math.nextafter(2., 0.), 2.]}}
            contract = query or {'kind': 'bounds', 'min': [None, None, None], 'max': [None, None, 1], 'tolerance': 0}
            proc = subprocess.run([os.environ['USVM_OPENSCAD_TEST_CLI'], 'analyze', str(model),
                                   '--geometry-engine', 'ideal-csg-z', '--geometry', json.dumps(contract),
                                   '--inputs', json.dumps(values), '--trig-mode', 'interval',
                                   '--interval-max-boxes', str(boxes)], text=True, capture_output=True, timeout=60)
            return proc.returncode, json.loads(proc.stdout)

    def test_adjacent_inputs_with_opposite_ideal_heights(self):
        code, report = self.execute('cube([1, 1, floor(r)]);')
        self.assertEqual((code, report['status']), (1, 'ideal_mixed'), report)
        cover = report['analysis']['idealCoverage']
        self.assertTrue(cover['complete'])
        leaves = sorted((leaf['inputs']['r'], leaf['idealCsgZ']['relation']) for leaf in cover['leaves'])
        left = math.nextafter(2., 0.)
        self.assertEqual(leaves, [([left, left], 'satisfied'), ([2., 2.], 'violated')])
        self.assertEqual(report['analysis']['metrics']['pointsChecked'], 0)
        self.assertEqual(report['analysis']['metrics']['geometryEvaluations'], 0)
        self.assertNotIn('replay', report)

    def test_partial_domain_cannot_acquire_a_verdict(self):
        code, report = self.execute('cube([1, 1, floor(r)]);', boxes=1)
        self.assertEqual((code, report['status']), (3, 'budget_exhausted'), report)
        self.assertFalse(report['analysis']['idealCoverage']['complete'])
        self.assertNotIn('replay', report)

    def test_failed_source_assertion_cannot_be_certified(self):
        code, report = self.execute('cube([r,1,1]); assert(false, "reject this input");')
        self.assertEqual(code, 3, report)
        self.assertFalse(report['analysis']['idealCoverage']['complete'])
        self.assertNotIn('replay', report)

    def test_refine_uncertain_cube_size_but_stop_for_unsupported_shapes(self):
        for size, domain in [('r*r+1', [-2, 2]), ('r*r-3*r+3', [1, 2])]:
            with self.subTest(size=size):
                code, report = self.execute(f'cube([{size},1,1]);', domain=domain)
                self.assertEqual((code, report['status']), (0, 'ideal_satisfied'), report)
                boxes = report['analysis']['metrics']['boxesChecked']
                if size == 'r*r+1':
                    self.assertEqual(boxes, 1)
                else:
                    self.assertGreater(boxes, 1)
                self.assertTrue(report['analysis']['idealCoverage']['complete'])
        code, report = self.execute('sphere(r);', domain=[1, 2])
        self.assertEqual((code, report['status']), (3, 'inconclusive'), report)
        self.assertEqual(report['analysis']['metrics']['boxesChecked'], 1)

    def test_horizontal_bound_is_not_silently_dropped(self):
        code, report = self.execute('cube([r,1,1]);', query={
            'kind': 'bounds', 'min': [None, None, None], 'max': [5, None, 1], 'tolerance': .001})
        self.assertEqual((code, report['status']), (2, 'error'), report)
