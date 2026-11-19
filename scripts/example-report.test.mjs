import assert from 'node:assert/strict';
import test from 'node:test';
import { verifyExampleReport } from './example-report.mjs';

test('the installed example must report each expected operator and verdict once', () => {
  const rows = [
    ':#0\tNegateComparison\tAge.kt\t1\tKILLED\t24',
    ':#1\tConditionalBoundary\tAge.kt\t1\tSURVIVED\t24',
    ':#2\tTrueReturn\tAge.kt\t1\tSURVIVED\t22',
    ':#3\tFalseReturn\tAge.kt\t1\tKILLED\t22',
  ];
  verifyExampleReport(rows.toReversed().join('\r\n'));
  assert.throws(() => verifyExampleReport(rows.slice(0, 2).join('\n')));
  assert.throws(() => verifyExampleReport(rows.join('\n').replace('KILLED', 'SURVIVED')));
  assert.throws(() => verifyExampleReport([rows[0], rows[1], rows[2], rows[0]].join('\n')));
});
