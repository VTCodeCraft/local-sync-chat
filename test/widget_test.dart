import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

import 'package:local_sync_chat/main.dart';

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
}
