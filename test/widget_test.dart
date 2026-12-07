import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'package:local_sync_chat/chat_screen.dart';
import 'package:local_sync_chat/main.dart';
import 'package:local_sync_chat/nearby_device.dart';
import 'package:local_sync_chat/wifi_conversation.dart';

void main() {
  testWidgets(
    'selects a device, approves pairing, and sends a preview message',
    (tester) async {
      await tester.pumpWidget(const LocalSyncChatApp());
      expect(find.text('Nearby devices'), findsOneWidget);

      await tester.tap(find.text('Alex’s Pixel'));
      await tester.pumpAndSettle();
      expect(find.text('Pair with Alex’s Pixel'), findsOneWidget);
      expect(find.text('482 691'), findsOneWidget);

      await tester.tap(find.text('Approve connection'));
      await tester.pumpAndSettle();
      expect(find.widgetWithText(AppBar, 'Alex’s Pixel'), findsOneWidget);
      expect(find.text('Sample chat'), findsOneWidget);

      final composer = find.byType(TextField);
      final send = find.widgetWithIcon(IconButton, Icons.send_rounded);
      await tester.enterText(composer, '   ');
      await tester.pump();
      expect(tester.widget<IconButton>(send).onPressed, isNull);

      await tester.enterText(composer, 'Hi from the preview');
      await tester.pump();
      await tester.tap(send);
      await tester.pumpAndSettle();
      expect(find.text('Hi from the preview'), findsOneWidget);
      expect(tester.widget<TextField>(composer).controller?.text, isEmpty);

      await tester.tap(find.byType(BackButton));
      await tester.pumpAndSettle();
      expect(find.text('Nearby devices'), findsOneWidget);
    },
  );

  testWidgets('canceling a pairing preview returns to Nearby Devices', (
    tester,
  ) async {
    await tester.pumpWidget(const LocalSyncChatApp());
    expect(find.text('Bluetooth'), findsOneWidget);

    await tester.tap(find.text('Sam’s Galaxy'));
    await tester.pumpAndSettle();
    expect(find.text('Pair with Sam’s Galaxy'), findsOneWidget);

    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();
    expect(find.text('Nearby devices'), findsOneWidget);
    expect(find.text('Sample chat'), findsNothing);
  });

  testWidgets('queues offline text and retries the same saved message', (
    tester,
  ) async {
    const peer = 'trusted-device';
    const id = 'message-id';
    const channel = MethodChannel('local_sync_chat/pairing');
    final connection = ValueNotifier<String?>(null);
    final transport = ValueNotifier<DeviceTransport?>(null);
    final attempt = ValueNotifier<DeliveryAttempt?>(null);
    final events =
        StreamController<
          ({String peer, ConversationMessage message})
        >.broadcast();
    final calls = <MethodCall>[];
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      return switch (call.method) {
        'history' => {'messages': [], 'hasMore': false},
        'send' => {
          'sequence': 1,
          'id': id,
          'text': 'Saved offline',
          'outgoing': true,
          'delivered': false,
        },
        _ => null,
      };
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));

    await tester.pumpWidget(
      MaterialApp(
        home: ChatScreen(
          device: const NearbyDevice(
            name: 'Test phone',
            transport: DeviceTransport.wifi,
          ),
          live: WifiConversation(
            id: peer,
            channel: channel,
            connectedPeer: connection,
            connectedTransport: transport,
            deliveryAttempt: attempt,
            changes: events.stream,
          ),
        ),
      ),
    );
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), 'Saved offline');
    await tester.pump();
    await tester.tap(find.widgetWithIcon(IconButton, Icons.send_rounded));
    await tester.pumpAndSettle();
    expect(calls.last.arguments, {'id': peer, 'text': 'Saved offline'});
    expect(find.text('Saved offline'), findsOneWidget);
    expect(find.text('Queued'), findsOneWidget);

    transport.value = DeviceTransport.bluetooth;
    connection.value = peer;
    attempt.value = (peer: peer, messageId: id, failed: false);
    await tester.pump();
    expect(find.text('Sending…'), findsOneWidget);
    expect(find.text('Connected over Bluetooth'), findsOneWidget);
    attempt.value = (peer: peer, messageId: id, failed: true);
    await tester.pump();
    expect(find.text('Failed'), findsOneWidget);
    await tester.tap(find.text('Retry'));
    await tester.pumpAndSettle();
    expect(calls.last.method, 'retry');
    expect(calls.last.arguments, {'id': peer, 'message': id});

    events.add((
      peer: peer,
      message: const ConversationMessage(
        sequence: 1,
        id: id,
        text: 'Saved offline',
        isMine: true,
        delivered: true,
      ),
    ));
    await tester.pumpAndSettle();
    expect(find.text('Delivered'), findsOneWidget);
    expect(find.text('Retry'), findsNothing);
    expect(find.text('Saved offline'), findsOneWidget);

    connection.value = null;
    await tester.pump();
    expect(find.text('Offline · messages will queue'), findsOneWidget);
    transport.value = DeviceTransport.wifi;
    connection.value = peer;
    await tester.pump();
    expect(find.text('Connected over Wi-Fi'), findsOneWidget);
    expect(find.text('Saved offline'), findsOneWidget);

    await tester.pumpWidget(const SizedBox.shrink());
    await events.close();
    connection.dispose();
    transport.dispose();
    attempt.dispose();
  });
}
