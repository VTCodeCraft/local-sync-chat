import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'nearby_device.dart';
import 'wifi_conversation.dart';

class AttachmentsScreen extends StatefulWidget {
  const AttachmentsScreen({super.key, required this.conversation});

  final WifiConversation conversation;

  @override
  State<AttachmentsScreen> createState() => _AttachmentsScreenState();
}

class _AttachmentsScreenState extends State<AttachmentsScreen> {
  late final StreamSubscription<({String peer, bool offer})> _subscription;
  List<ChatAttachment>? _items;
  bool _loading = false;
  bool _reload = false;
  bool _busy = false;
  String? _loadError;

  WifiConversation get _conversation => widget.conversation;

  @override
  void initState() {
    super.initState();
    _subscription = _conversation.mediaChanges.listen((event) {
      if (event.peer == _conversation.id) unawaited(_refresh());
    });
    _conversation.connectedPeer.addListener(_connectionChanged);
    unawaited(_refresh());
  }

  void _connectionChanged() {
    setState(() {});
    unawaited(_refresh());
  }

  Future<void> _refresh() async {
    if (_loading) {
      _reload = true;
      return;
    }
    _loading = true;
    do {
      _reload = false;
      try {
        final items = await _conversation.attachments();
        if (mounted) {
          setState(() {
            _items = items;
            _loadError = null;
          });
        }
      } on PlatformException catch (error) {
        if (mounted) {
          setState(
            () => _loadError = error.message ?? 'Could not load attachments.',
          );
        }
      }
    } while (mounted && _reload);
    _loading = false;
  }

  Future<void> _run(String action, [ChatAttachment? item]) async {
    setState(() => _busy = true);
    try {
      final result = await _conversation.mediaAction(action, item);
      if (action == 'pick' && result == false) {
        _notice('File saved. Reconnect, then tap Send offer.');
      }
      if (action == 'save' && result == true) _notice('File saved.');
    } on PlatformException catch (error) {
      _notice(error.message ?? 'The file action failed.');
    } finally {
      if (mounted) {
        setState(() => _busy = false);
        unawaited(_refresh());
      }
    }
  }

  void _notice(String message) {
    if (mounted) {
      ScaffoldMessenger.of(
        context,
      ).showSnackBar(SnackBar(content: Text(message)));
    }
  }

  @override
  void dispose() {
    unawaited(_subscription.cancel());
    _conversation.connectedPeer.removeListener(_connectionChanged);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final connected = _conversation.isConnected;
    return Scaffold(
      appBar: AppBar(title: const Text('Attachments')),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 600),
            child: Column(
              children: [
                Padding(
                  padding: const EdgeInsets.all(16),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      FilledButton.icon(
                        onPressed: connected && !_busy
                            ? () => _run('pick')
                            : null,
                        icon: const Icon(Icons.attach_file),
                        label: const Text('Choose photo or video'),
                      ),
                      if (_conversation.transport == DeviceTransport.bluetooth)
                        const Padding(
                          padding: EdgeInsets.only(top: 8),
                          child: Text(
                            'Bluetooth transfers are slower. Use Wi-Fi for large videos.',
                          ),
                        )
                      else if (!connected)
                        const Padding(
                          padding: EdgeInsets.only(top: 8),
                          child: Text(
                            'Reconnect to this device to send or receive files.',
                          ),
                        ),
                      if (_loadError case final error?)
                        Row(
                          children: [
                            Expanded(child: Text(error)),
                            TextButton(
                              onPressed: _refresh,
                              child: const Text('Retry'),
                            ),
                          ],
                        ),
                    ],
                  ),
                ),
                Expanded(child: _buildList()),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _buildList() {
    final items = _items;
    if (items == null) {
      return _loadError == null
          ? const Center(child: CircularProgressIndicator())
          : const SizedBox.shrink();
    }
    if (items.isEmpty) return const Center(child: Text('No attachments yet.'));
    return ListView.builder(
      padding: const EdgeInsets.fromLTRB(12, 0, 12, 12),
      itemCount: items.length,
      itemBuilder: (context, index) => _buildItem(items[index]),
    );
  }

  Widget _buildItem(ChatAttachment item) {
    final actions = switch (item.status) {
      'offered' when !item.outgoing => [
        ('Accept', 'accept'),
        ('Decline', 'decline'),
      ],
      'offered' || 'paused' || 'failed' => [
        item.outgoing ? ('Send offer', 'offer') : ('Resume', 'accept'),
        ('Cancel', 'cancel'),
      ],
      'transferring' => [('Cancel', 'cancel')],
      'complete' => [('Open', 'view'), ('Save', 'save'), ('Share', 'share')],
      _ => <(String, String)>[],
    };
    final progress = (item.bytes / item.size).clamp(0.0, 1.0);
    final status = switch (item.status) {
      'offered' => item.outgoing ? 'Waiting for acceptance' : 'Ready to accept',
      'transferring' => 'Transferring · ${(progress * 100).floor()}%',
      'paused' => 'Paused',
      'complete' => 'Complete',
      'declined' => 'Declined',
      'canceled' => 'Canceled',
      'failed' => 'Transfer failed',
      _ => item.status,
    };
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(
                  item.mime.startsWith('image/')
                      ? Icons.photo_outlined
                      : Icons.videocam_outlined,
                ),
                const SizedBox(width: 12),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        item.name,
                        style: Theme.of(context).textTheme.titleSmall,
                      ),
                      Text(
                        '${item.outgoing ? 'Outgoing' : 'Incoming'} · ${_formatSize(item.size)}',
                      ),
                    ],
                  ),
                ),
              ],
            ),
            const SizedBox(height: 8),
            Text(status),
            if (item.status == 'transferring' || item.status == 'paused')
              Padding(
                padding: const EdgeInsets.only(top: 6),
                child: LinearProgressIndicator(
                  value: progress,
                  semanticsLabel: 'Transfer progress',
                ),
              ),
            if (actions.isNotEmpty)
              Wrap(
                spacing: 6,
                children: [
                  for (final (label, action) in actions)
                    TextButton(
                      onPressed:
                          !_busy &&
                              (_conversation.isConnected ||
                                  action == 'cancel' ||
                                  item.status == 'complete')
                          ? () => _run(action, item)
                          : null,
                      child: Text(label),
                    ),
                ],
              ),
          ],
        ),
      ),
    );
  }

  String _formatSize(int bytes) {
    if (bytes >= 1024 * 1024) {
      return '${(bytes / (1024 * 1024)).toStringAsFixed(1)} MiB';
    }
    if (bytes >= 1024) return '${(bytes / 1024).toStringAsFixed(1)} KiB';
    return '$bytes B';
  }
}
