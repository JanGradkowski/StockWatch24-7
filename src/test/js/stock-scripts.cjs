// The stock page's scripts as one text, in the order the page loads them.
const fs = require('node:fs');

const page = fs.readFileSync('src/main/resources/templates/stock.html', 'utf8');
const files = [...page.matchAll(/@\{\/js\/(stock-workspace[^}]*\.js)\}/g)].map(match => match[1]);

exports.files = files;
exports.text = files.map(file => fs.readFileSync(`src/main/resources/static/js/${file}`, 'utf8')).join('\n');
