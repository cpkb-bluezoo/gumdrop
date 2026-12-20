// node:http (HTTP/1.1) or node:http2, answering GET with 13 bytes over TLS,
// one process for each processor as in production.
// Arguments: http1|http2 port certificate key
'use strict';
const cluster = require('node:cluster');
const fs = require('node:fs');
const os = require('node:os');

const [protocol, port, cert, key] = process.argv.slice(2);

if (cluster.isPrimary) {
  for (let i = 0; i < os.availableParallelism(); i++) {
    cluster.fork();
  }
} else {
  const options = { cert: fs.readFileSync(cert), key: fs.readFileSync(key) };
  const respond = (request, response) => {
    response.writeHead(200, { 'content-type': 'text/plain', 'content-length': '13' });
    response.end('Hello, World!');
  };
  const server = protocol === 'http2'
    ? require('node:http2').createSecureServer(options, respond)
    : require('node:https').createServer(options, respond);
  server.listen(Number(port));
}
