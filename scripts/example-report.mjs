import assert from 'node:assert/strict';

export function verifyExampleReport(report) {
  const pairs = report.trim().split(/\r?\n/).map(line => {
    const [, operator, , , verdict] = line.split('\t');
    return `${operator}=${verdict}`;
  });
  assert.deepEqual(pairs.sort(), [
    'ConditionalBoundary=SURVIVED', 'FalseReturn=KILLED', 'NegateComparison=KILLED', 'TrueReturn=SURVIVED',
  ]);
}
