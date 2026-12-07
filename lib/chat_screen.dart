import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'attachments_screen.dart';
import 'nearby_device.dart';
import 'wifi_conversation.dart';

class ChatScreen extends StatefulWidget {
  const ChatScreen({super.key, required this.device, this.live});

  final NearbyDevice device;
  final WifiConversation? live;

  @override
  State<ChatScreen> createState() => _ChatScreenState();
}

class _ChatScreenState extends State<ChatScreen> {
  final _composer = TextEditingController();
  final _scrollController = ScrollController();
  final _messages = <int, ConversationMessage>{};
  StreamSubscription<({String peer, ConversationMessage message})>?
  _subscription;
  StreamSubscription<({String peer, bool offer})>? _mediaSubscription;
  bool _hasMediaOffer = false;
  bool _loading = false;
  bool _sending = false;
  bool _hasMore = false;
  int? _oldestPageSequence;
  String? _historyError;
  int _sampleSequence = 2;

  bool get _canSend => !_sending;

  @override
  void initState() {
    super.initState();
    final live = widget.live;
    if (live == null) {
      _messages.addAll({
        1: const ConversationMessage(
          sequence: 1,
          id: 'sample-1',
          text: 'Hey, ready to test the chat?',
          isMine: false,
          delivered: true,
        ),
        2: const ConversationMessage(
          sequence: 2,
          id: 'sample-2',
          text: 'Yes, let’s give it a try.',
          isMine: true,
          delivered: true,
        ),
      });
      return;
    }

    _subscription = live.changes.listen((event) {
      if (mounted && event.peer == live.id) {
        setState(() => _merge(event.message));
      }
    });
    live.connectedPeer.addListener(_connectionChanged);
    live.deliveryAttempt.addListener(_connectionChanged);
    _mediaSubscription = live.mediaChanges.listen((event) {
      if (event.peer == live.id && (event.offer || _hasMediaOffer)) {
        unawaited(_checkMediaOffers(live));
      }
    });
    unawaited(_checkMediaOffers(live));
    unawaited(_loadHistory());
  }

  Future<void> _checkMediaOffers(WifiConversation live) async {
    try {
      final attachments = await live.attachments();
      final hasOffer = attachments.any(
        (file) => !file.outgoing && file.status == 'offered',
      );
      if (mounted && hasOffer != _hasMediaOffer) {
        setState(() => _hasMediaOffer = hasOffer);
      }
    } on PlatformException {
      // The attachment screen can display the error without blocking text chat.
    }
  }

  void _connectionChanged() => setState(() {});

  void _merge(ConversationMessage message) {
    final saved = _messages[message.sequence];
    if (saved?.delivered != true || message.delivered) {
      _messages[message.sequence] = message;
    }
  }

  Future<void> _loadHistory() async {
    final live = widget.live;
    if (live == null || _loading) return;
    setState(() {
      _loading = true;
      _historyError = null;
    });
    try {
      final page = await live.history(_oldestPageSequence);
      if (!mounted) return;
      setState(() {
        page.messages.forEach(_merge);
        _hasMore = page.hasMore;
        if (page.messages.isNotEmpty) {
          _oldestPageSequence = page.messages.last.sequence;
        }
      });
    } on PlatformException catch (error) {
      if (mounted) {
        setState(
          () => _historyError = error.message ?? 'Could not load chat history.',
        );
      }
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _sendMessage() async {
    final text = _composer.text.trim();
    final live = widget.live;
    if (!_canSend || text.isEmpty) return;

    if (live == null) {
      final sequence = ++_sampleSequence;
      setState(
        () => _merge(
          ConversationMessage(
            sequence: sequence,
            id: 'sample-$sequence',
            text: text,
            isMine: true,
            delivered: true,
          ),
        ),
      );
      _composer.clear();
    } else {
      if (utf8.encode(text).length > WifiConversation.maxBytes) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(
            content: Text('This message is over 4 KB. Shorten it to send.'),
          ),
        );
        return;
      }
      final draft = _composer.text;
      final saved = await _submit(text: text);
      if (!mounted || !saved) return;
      if (_composer.text == draft) _composer.clear();
    }
    if (_scrollController.hasClients) _scrollController.jumpTo(0);
  }

  Future<bool> _submit({String? text, String? retryId}) async {
    final live = widget.live!;
    if (!_canSend) return false;
    setState(() => _sending = true);
    try {
      final saved = await live.send(text: text, retryId: retryId);
      if (mounted && saved != null) {
        setState(() => _merge(saved));
      }
      return true;
    } on PlatformException catch (error) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(error.message ?? 'Could not send the message.'),
          ),
        );
      }
      return false;
    } finally {
      if (mounted) setState(() => _sending = false);
    }
  }

  @override
  void dispose() {
    unawaited(_subscription?.cancel());
    unawaited(_mediaSubscription?.cancel());
    widget.live?.connectedPeer.removeListener(_connectionChanged);
    widget.live?.deliveryAttempt.removeListener(_connectionChanged);
    _composer.dispose();
    _scrollController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final live = widget.live;
    final messages = _messages.values.toList()
      ..sort((a, b) => b.sequence.compareTo(a.sequence));
    final showsHistoryControl = _hasMore || _loading || _historyError != null;

    return Scaffold(
      appBar: AppBar(
        title: Text(widget.device.name),
        actions: [
          if (live != null)
            IconButton(
              tooltip: _hasMediaOffer
                  ? 'Attachments, new offer'
                  : 'Attachments',
              onPressed: () => Navigator.of(context).push<void>(
                MaterialPageRoute(
                  builder: (_) => AttachmentsScreen(conversation: live),
                ),
              ),
              icon: Badge(
                isLabelVisible: _hasMediaOffer,
                child: const Icon(Icons.attach_file),
              ),
            ),
        ],
      ),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 600),
            child: Column(
              children: [
                Padding(
                  padding: const EdgeInsets.fromLTRB(20, 8, 20, 4),
                  child: Text(
                    live == null
                        ? 'Sample chat'
                        : live.transport != null
                        ? 'Connected over ${live.transport!.label}'
                        : 'Offline · messages will queue',
                    style: theme.textTheme.labelLarge?.copyWith(
                      color: colors.onSurfaceVariant,
                    ),
                  ),
                ),
                Expanded(
                  child: LayoutBuilder(
                    builder: (context, constraints) => ListView.builder(
                      controller: _scrollController,
                      reverse: true,
                      keyboardDismissBehavior:
                          ScrollViewKeyboardDismissBehavior.onDrag,
                      padding: const EdgeInsets.all(16),
                      itemCount: messages.isEmpty && !showsHistoryControl
                          ? 1
                          : messages.length + (showsHistoryControl ? 1 : 0),
                      itemBuilder: (context, index) {
                        if (index == messages.length) {
                          if (_loading) return const LinearProgressIndicator();
                          if (showsHistoryControl) {
                            return Column(
                              children: [
                                if (_historyError case final error?)
                                  Text(error),
                                TextButton(
                                  onPressed: _loadHistory,
                                  child: Text(
                                    _historyError == null
                                        ? 'Load earlier messages'
                                        : 'Retry loading history',
                                  ),
                                ),
                              ],
                            );
                          }
                          return const Center(child: Text('No messages yet.'));
                        }

                        final message = messages[index];
                        final attempt = live?.deliveryAttempt.value;
                        final currentAttempt =
                            attempt != null &&
                                attempt.peer == live?.id &&
                                attempt.messageId == message.id
                            ? attempt
                            : null;
                        final deliveryLabel = message.delivered
                            ? 'Delivered'
                            : switch (currentAttempt?.failed) {
                                true => 'Failed',
                                false => 'Sending…',
                                null => 'Queued',
                              };
                        return Padding(
                          padding: const EdgeInsets.only(bottom: 8),
                          child: Align(
                            alignment: message.isMine
                                ? AlignmentDirectional.centerEnd
                                : AlignmentDirectional.centerStart,
                            child: ConstrainedBox(
                              constraints: BoxConstraints(
                                maxWidth: constraints.maxWidth * 0.78,
                              ),
                              child: DecoratedBox(
                                decoration: BoxDecoration(
                                  color: message.isMine
                                      ? colors.primaryContainer
                                      : colors.surfaceContainerHigh,
                                  borderRadius: BorderRadius.circular(16),
                                ),
                                child: Padding(
                                  padding: const EdgeInsets.symmetric(
                                    horizontal: 14,
                                    vertical: 10,
                                  ),
                                  child: Column(
                                    mainAxisSize: MainAxisSize.min,
                                    crossAxisAlignment: message.isMine
                                        ? CrossAxisAlignment.end
                                        : CrossAxisAlignment.start,
                                    children: [
                                      Text(
                                        message.text,
                                        semanticsLabel:
                                            '${message.isMine ? 'You' : widget.device.name}: ${message.text}',
                                        style: theme.textTheme.bodyLarge
                                            ?.copyWith(
                                              color: message.isMine
                                                  ? colors.onPrimaryContainer
                                                  : colors.onSurface,
                                            ),
                                      ),
                                      if (live != null && message.isMine) ...[
                                        Text(
                                          deliveryLabel,
                                          style: theme.textTheme.labelSmall
                                              ?.copyWith(
                                                color:
                                                    colors.onPrimaryContainer,
                                              ),
                                        ),
                                        if (!message.delivered &&
                                            currentAttempt?.failed == true &&
                                            live.isConnected)
                                          TextButton(
                                            onPressed: _canSend
                                                ? () => _submit(
                                                    retryId: message.id,
                                                  )
                                                : null,
                                            child: const Text('Retry'),
                                          ),
                                      ],
                                    ],
                                  ),
                                ),
                              ),
                            ),
                          ),
                        );
                      },
                    ),
                  ),
                ),
                Padding(
                  padding: const EdgeInsets.fromLTRB(16, 8, 16, 12),
                  child: Row(
                    crossAxisAlignment: CrossAxisAlignment.end,
                    children: [
                      Expanded(
                        child: TextField(
                          controller: _composer,
                          minLines: 1,
                          maxLines: 4,
                          textCapitalization: TextCapitalization.sentences,
                          textInputAction: TextInputAction.send,
                          onSubmitted: (_) => _sendMessage(),
                          decoration: InputDecoration(
                            hintText: 'Message',
                            filled: true,
                            fillColor: colors.surfaceContainerHigh,
                            border: OutlineInputBorder(
                              borderRadius: BorderRadius.circular(22),
                              borderSide: BorderSide.none,
                            ),
                          ),
                        ),
                      ),
                      const SizedBox(width: 8),
                      ValueListenableBuilder<TextEditingValue>(
                        valueListenable: _composer,
                        builder: (context, value, _) => IconButton.filled(
                          tooltip: 'Send message',
                          onPressed: _canSend && value.text.trim().isNotEmpty
                              ? _sendMessage
                              : null,
                          icon: const Icon(Icons.send_rounded),
                        ),
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
