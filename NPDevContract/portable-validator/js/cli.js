#!/usr/bin/env node
'use strict';
// Same report and exit codes as the Java command: 0 valid (warnings allowed), 2 invalid, 64 wrong use.
const USAGE = 'usage: npdev-validate <model.json>\n       npdev-validate --help | --version';
const args = process.argv.slice(2);

if (args.length === 1 && (args[0] === '--help' || args[0] === '-h')) {
  console.log(USAGE + '\nPrints the report as JSON. Exit 0 valid (warnings allowed), 2 invalid, 64 wrong use.');
} else if (args.length === 1 && (args[0] === '--version' || args[0] === '-v')) {
  console.log(require('./package.json').version);
} else if (args.length !== 1) {
  console.error(USAGE);
  process.exitCode = 64;
} else {
  const report = require('./npdev-validator.js').validateFile(args[0]);
  console.log(JSON.stringify(report, null, 2));
  process.exitCode = report.status === 'failed' ? 2 : 0;
}
