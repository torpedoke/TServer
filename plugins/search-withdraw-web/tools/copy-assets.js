'use strict';

const fs = require('fs');
const path = require('path');

const root = path.join(__dirname, '..');
const output = path.join(root, 'build', 'web', 'panel');
fs.mkdirSync(output, { recursive: true });
for (const name of ['index.html', 'panel.css']) {
  fs.copyFileSync(path.join(root, 'web', name), path.join(output, name));
}
