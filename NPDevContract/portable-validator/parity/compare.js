'use strict';
// node compare.js <npdev-validator.js> <answers.ndjson> <differences.ndjson> <part> <parts>
// Every answer of the JavaScript validator against the Java one; part 0 of 4 takes lines 0, 4, 8, ...
const fs = require('fs');
const readline = require('readline');
const { isDeepStrictEqual } = require('util');
const { validateFile } = require(process.argv[2]);

(async () => {
  const lines = readline.createInterface({ input: fs.createReadStream(process.argv[3], 'utf8'), crlfDelay: Infinity });
  const part = +process.argv[5], parts = +process.argv[6];
  let same = 0, at = -1;
  const times = [], different = [];
  for await (const line of lines) {
    if (++at % parts !== part) continue;
    const one = JSON.parse(line), began = performance.now();
    let got;
    try {
      got = validateFile(one.model, { packCache: one.cache, packMirrors: [] });
    } catch (problem) {
      got = { crashed: String((problem && problem.stack) || problem).slice(0, 1500) };
    }
    times.push(performance.now() - began);
    // One key order for both: the order of diagnostics counts, the order of keys inside one does not.
    if (one.graph !== undefined && isDeepStrictEqual(got, one.expected)) {
      const graph = validateFile(one.model, { packCache: one.cache, packMirrors: [], ask: 'graph' }).graph ?? null;
      if (!isDeepStrictEqual(graph, one.graph)) got = { crashed: 'the graph differs: ' + JSON.stringify(graph).slice(0, 1200) };
      const composed = validateFile(one.model, { packCache: one.cache, packMirrors: [], ask: 'compose' }).model ?? null;
      if (!isDeepStrictEqual(composed, one.composed)) got = { crashed: 'the composed model differs: ' + JSON.stringify(composed).slice(0, 1200) };
    }
    if (isDeepStrictEqual(got, one.expected)) same++;
    else different.push({ id: one.id, model: one.model, java: one.expected, other: got });
  }
  const sorted = [...times].sort((a, b) => a - b);
  console.log(JSON.stringify({ language: 'JavaScript', answers: times.length, same, firstMs: Math.round(times[0]),
    medianMs: +sorted[sorted.length >> 1].toFixed(1), slowestMs: Math.round(sorted[sorted.length - 1]) }));
  fs.writeFileSync(process.argv[4], different.map((d) => JSON.stringify(d)).join('\n'));
  process.exitCode = different.length ? 1 : 0;
})();
