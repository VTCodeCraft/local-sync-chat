import 'package:flutter/material.dart';

import 'nearby_device.dart';

class ChatScreen extends StatefulWidget {
  const ChatScreen({super.key, required this.device});

  final NearbyDevice device;

  @override
  State<ChatScreen> createState() => _ChatScreenState();
}

class _ChatScreenState extends State<ChatScreen> {
  final _composer = TextEditingController();
  final _messages = [
    'Hey, ready to test the chat?',
    'Yes, let’s give it a try.',
  ];

  void _send() {
    final value = _composer.text.trim();
    if (value.isEmpty) return;
    setState(() => _messages.add(value));
    _composer.clear();
  }

  @override
  void dispose() {
    _composer.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: Text(widget.device.name)),
      body: SafeArea(
        child: Column(
          children: [
            const Text('Sample chat'),
            Expanded(
              child: ListView(
                children: [
                  for (final text in _messages) ListTile(title: Text(text)),
                ],
              ),
            ),
            Padding(
              padding: const EdgeInsets.all(12),
              child: Row(
                children: [
                  Expanded(
                    child: TextField(
                      controller: _composer,
                      decoration: const InputDecoration(labelText: 'Message'),
                      onSubmitted: (_) => _send(),
                    ),
                  ),
                  ValueListenableBuilder(
                    valueListenable: _composer,
                    builder: (context, value, child) => IconButton(
                      onPressed: value.text.trim().isEmpty ? null : _send,
                      tooltip: 'Send message',
                      icon: const Icon(Icons.send_rounded),
                    ),
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }
}
