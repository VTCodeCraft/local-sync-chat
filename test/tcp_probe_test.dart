import 'dart:async';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:local_sync_chat/tcp_probe.dart';

void main() {
  test('TCP test payload makes a round trip over a real socket', () async {
    final reply = Completer<void>();
    final host = await TcpProbeHost.start(reply.complete);
    addTearDown(host.stop);

    await sendTcpProbe(InternetAddress.loopbackIPv4.address, host.port);
    await reply.future.timeout(const Duration(seconds: 2));
  });

  test(
    'an unexpected payload receives no reply and does not stop the host',
    () async {
      final host = await TcpProbeHost.start(() {});
      addTearDown(host.stop);
      final client = await Socket.connect(
        InternetAddress.loopbackIPv4,
        host.port,
      );
      addTearDown(client.destroy);

      client.write('not a test probe\n');
      await client.flush();
      expect(await client.expand((bytes) => bytes).toList(), isEmpty);
      await sendTcpProbe(InternetAddress.loopbackIPv4.address, host.port);
    },
  );
}
