#!/usr/bin/env node
'use strict';
// Same report and exit codes as the Java command: 0 valid (warnings allowed), 2 invalid, 64 wrong use.
const { validateFile } = require('./npdev-validator.js');

if (process.argv.length !== 3) {
  console.error('usage: npdev-validate <model.json>');
  process.exit(64);
}
const report = validateFile(process.argv[2]);
console.log(JSON.stringify(report, null, 2));
process.exitCode = report.status === 'failed' ? 2 : 0;
