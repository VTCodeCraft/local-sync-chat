import 'dart:async';
import 'dart:io';

const _request = 'SYNC_PING\n';
const _reply = 'SYNC_PONG\n';
const _timeout = Duration(seconds: 5);

class TcpProbeHost {
  TcpProbeHost._(this._server, this._onProbe) {
    _subscription = _server.listen(_accept);
  }

  final ServerSocket _server;
  final void Function() _onProbe;
  final _clients = <Socket>{};
  late final StreamSubscription<Socket> _subscription;

  int get port => _server.port;

  static Future<TcpProbeHost> start(void Function() onProbe) async {
    final server = await ServerSocket.bind(InternetAddress.anyIPv4, 0);
    return TcpProbeHost._(server, onProbe);
  }

  void _accept(Socket client) {
    if (_clients.length >= 8) {
      client.destroy();
      return;
    }
    _clients.add(client);
    unawaited(_replyTo(client));
  }

  Future<void> _replyTo(Socket client) async {
    try {
      await _expect(client, _request);
      client.write(_reply);
      await client.flush().timeout(_timeout);
      await client.close().timeout(_timeout);
      _onProbe();
    } on Exception {
      // A disconnected client or invalid probe only ends its own connection.
    } finally {
      _clients.remove(client);
      client.destroy();
    }
  }

  Future<void> stop() async {
    await _subscription.cancel();
    for (final client in _clients.toList()) {
      client.destroy();
    }
    await _server.close();
  }
}

Future<void> sendTcpProbe(String address, int port) async {
  final socket = await Socket.connect(address, port, timeout: _timeout);
  try {
    socket.write(_request);
    await socket.flush().timeout(_timeout);
    await _expect(socket, _reply);
  } finally {
    socket.destroy();
  }
}

Future<void> _expect(Socket socket, String expected) async {
  final bytes = expected.codeUnits;
  var offset = 0;
  await for (final chunk in socket.timeout(_timeout)) {
    for (final byte in chunk) {
      if (offset >= bytes.length || byte != bytes[offset++]) {
        throw const FormatException('Unexpected connection test data');
      }
    }
    if (offset == bytes.length) return;
  }
  throw const FormatException('Incomplete connection test data');
}
