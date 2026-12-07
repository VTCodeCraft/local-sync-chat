import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'nearby_device.dart';

typedef DeliveryAttempt = ({String peer, String messageId, bool failed});

class ConversationMessage {
  const ConversationMessage({
    required this.sequence,
    required this.id,
    required this.text,
    required this.isMine,
    required this.delivered,
  });

  factory ConversationMessage.fromMap(Map<Object?, Object?> map) =>
      ConversationMessage(
        sequence: map['sequence']! as int,
        id: map['id']! as String,
        text: map['text']! as String,
        isMine: map['outgoing']! as bool,
        delivered: map['delivered']! as bool,
      );

  final int sequence;
  final String id;
  final String text;
  final bool isMine;
  final bool delivered;
}

class ChatAttachment {
  ChatAttachment.fromMap(Map<Object?, Object?> map)
    : id = map['id']! as String,
      name = map['name']! as String,
      mime = map['mime']! as String,
      size = map['size']! as int,
      bytes = map['bytes']! as int,
      status = map['status']! as String,
      outgoing = map['outgoing']! as bool;

  final String id;
  final String name;
  final String mime;
  final int size;
  final int bytes;
  final String status;
  final bool outgoing;
}

class WifiConversation {
  const WifiConversation({
    required this.id,
    required this.channel,
    required this.connectedPeer,
    required this.deliveryAttempt,
    required this.changes,
    this.connectedTransport,
    this.mediaChanges = const Stream.empty(),
    this.onFileWindowChanged,
  });

  static const maxBytes = 4096;

  final String id;
  final MethodChannel channel;
  final ValueListenable<String?> connectedPeer;
  final ValueListenable<DeviceTransport?>? connectedTransport;
  final ValueListenable<DeliveryAttempt?> deliveryAttempt;
  final Stream<({String peer, ConversationMessage message})> changes;
  final Stream<({String peer, bool offer})> mediaChanges;
  final void Function(bool open)? onFileWindowChanged;

  bool get isConnected => connectedPeer.value == id;
  DeviceTransport? get transport =>
      isConnected ? connectedTransport?.value ?? DeviceTransport.wifi : null;

  Future<List<ChatAttachment>> attachments() async {
    final saved = await channel.invokeListMethod<Map<Object?, Object?>>(
      'listMedia',
      {'id': id},
    );
    return [for (final item in saved ?? []) ChatAttachment.fromMap(item)];
  }

  Future<bool?> mediaAction(String action, [ChatAttachment? item]) async {
    final opensFileWindow = const {
      'pick',
      'view',
      'save',
      'share',
    }.contains(action);
    if (opensFileWindow) onFileWindowChanged?.call(true);
    try {
      return await channel.invokeMethod<bool>('${action}Media', {
        'id': id,
        'file': ?item?.id,
        'outgoing': ?item?.outgoing,
      });
    } finally {
      if (opensFileWindow) onFileWindowChanged?.call(false);
    }
  }

  Future<({List<ConversationMessage> messages, bool hasMore})> history(
    int? before,
  ) async {
    final page = await channel.invokeMapMethod<String, Object?>('history', {
      'id': id,
      'before': ?before,
    });
    return (
      messages: [
        for (final item in page!['messages']! as List)
          ConversationMessage.fromMap(item as Map<Object?, Object?>),
      ],
      hasMore: page['hasMore']! as bool,
    );
  }

  Future<ConversationMessage?> send({String? text, String? retryId}) async {
    final saved = await channel.invokeMapMethod<Object?, Object?>(
      retryId == null ? 'send' : 'retry',
      {'id': id, 'text': ?text, 'message': ?retryId},
    );
    return saved == null ? null : ConversationMessage.fromMap(saved);
  }
}
