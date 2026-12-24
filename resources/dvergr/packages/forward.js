// As forward.py, for machines without Python.
const net = require('net');
const {spawn} = require('child_process');
const [socket, command, ...args] = process.argv.slice(2);
const server = net.createServer(from => {
  const to = net.connect(socket);
  from.on('error', () => to.destroy());
  to.on('error', () => from.destroy());
  from.pipe(to);
  to.pipe(from);
});
server.listen(8899, '127.0.0.1', () => {
  spawn(command, args, {stdio: 'inherit'}).on('exit', code => process.exit(code ?? 1));
});
