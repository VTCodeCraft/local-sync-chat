import 'dart:async';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'nearby_device.dart';
import 'tcp_probe.dart';

typedef _Peer = ({String id, String name});

class ConnectionTestScreen extends StatefulWidget {
  const ConnectionTestScreen({super.key});

  @override
  State<ConnectionTestScreen> createState() => _ConnectionTestScreenState();
}

class _ConnectionTestScreenState extends State<ConnectionTestScreen>
    with WidgetsBindingObserver {
  static const _channel = MethodChannel('local_sync_chat/connection_test');
  static const _instructions = 'Host on one phone. Find it from the other.';
  DeviceTransport _transport = DeviceTransport.wifi;
  List<_Peer> _peers = [];
  TcpProbeHost? _tcpHost;
  String _status = _instructions;
  bool _busy = false;
  bool _hosting = false;
  int _replies = 0;
  int _generation = 0;

  bool get _isBluetooth => _transport == DeviceTransport.bluetooth;
  bool get _isAndroid => defaultTargetPlatform == TargetPlatform.android;

  @override
  void initState() {
    super.initState();
    if (!_isAndroid) return;
    WidgetsBinding.instance.addObserver(this);
    _channel.setMethodCallHandler((call) async {
      if (call.method == 'bluetoothProbeReceived') _recordReply();
    });
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.paused && (_busy || _hosting)) {
      unawaited(_stop());
    }
  }

  @override
  void dispose() {
    ++_generation;
    if (_isAndroid) {
      WidgetsBinding.instance.removeObserver(this);
      _channel.setMethodCallHandler(null);
      unawaited(_closeResources());
    }
    super.dispose();
  }

  bool _isCurrent(int generation) => mounted && _generation == generation;

  void _recordReply() {
    if (mounted && (_hosting || _tcpHost != null)) {
      setState(() => _replies++);
    }
  }

  Future<void> _closeResources() async {
    final host = _tcpHost;
    _tcpHost = null;
    await host?.stop();
    try {
      await _channel.invokeMethod<void>('stop');
    } on PlatformException {
      // The platform can close its own resources as the Android activity ends.
    } on MissingPluginException {
      // The connection test is available through the Android activity.
    }
  }

  Future<void> _stop() async {
    final generation = ++_generation;
    setState(() {
      _busy = true;
      _hosting = false;
      _peers = [];
      _status = 'Stopping the test…';
    });
    await _closeResources();
    if (!_isCurrent(generation)) return;
    setState(() {
      _busy = false;
      _status = _instructions;
    });
  }

  Future<void> _run(
    String working,
    Future<String> Function(int generation) operation,
  ) async {
    final generation = ++_generation;
    setState(() {
      _busy = true;
      _status = working;
    });
    try {
      final result = await operation(generation);
      if (_isCurrent(generation)) setState(() => _status = result);
    } on Exception catch (error) {
      if (!_isCurrent(generation)) return;
      await _closeResources();
      if (!_isCurrent(generation)) return;
      setState(() {
        _hosting = false;
        _peers = [];
        _status = switch (error) {
          PlatformException(:final message) =>
            message ?? 'Connection test failed.',
          SocketException() =>
            'Could not reach the device. Check the Wi-Fi connection and try again.',
          TimeoutException() =>
            'The connection test timed out. Try again with both apps open.',
          FormatException(:final message) => message,
          _ => 'Connection test failed. Try again.',
        };
      });
    } finally {
      if (_isCurrent(generation)) setState(() => _busy = false);
    }
  }

  Future<bool> _prepare(int generation) async {
    if (!_isBluetooth) return true;
    final allowed = await _channel.invokeMethod<bool>('prepareBluetooth');
    if (!_isCurrent(generation)) return false;
    if (allowed != true) {
      throw PlatformException(
        code: 'permission',
        message: 'Allow Nearby devices access in Settings to test Bluetooth.',
      );
    }
    return true;
  }

  Future<void> _host() => _run('Starting the test host…', (generation) async {
    _peers = [];
    _replies = 0;
    if (!await _prepare(generation) || !_isCurrent(generation)) return '';
    final String details;
    if (_isBluetooth) {
      await _channel.invokeMethod<void>('hostBluetooth');
      details = 'Hosting over Bluetooth';
    } else {
      final host = await TcpProbeHost.start(_recordReply);
      if (!_isCurrent(generation)) {
        await host.stop();
        return '';
      }
      _tcpHost = host;
      final name = await _channel.invokeMethod<String>('hostLan', {
        'port': host.port,
      });
      details = 'Hosting $name on TCP port ${host.port}';
    }
    if (_isCurrent(generation)) _hosting = true;
    return details;
  });

  Future<void> _find() => _run('Looking for test hosts…', (generation) async {
    _peers = [];
    if (!await _prepare(generation) || !_isCurrent(generation)) return '';
    final results = await _channel.invokeListMethod<Map<Object?, Object?>>(
      _isBluetooth ? 'findBluetooth' : 'findLan',
    );
    if (!_isCurrent(generation)) return '';
    _peers = [
      for (final peer in results ?? [])
        (id: peer['id']! as String, name: peer['name']! as String),
    ];
    return _peers.isEmpty
        ? 'No test hosts found. Start hosting on the other phone and try again.'
        : 'Choose a device to send the test payload.';
  });

  Future<void> _test(_Peer peer) => _run('Testing ${peer.name}…', (
    generation,
  ) async {
    final elapsed = Stopwatch()..start();
    if (_isBluetooth) {
      await _channel.invokeMethod<void>('testBluetooth', {'id': peer.id});
    } else {
      final endpoint = await _channel.invokeMapMethod<String, Object?>(
        'resolveLan',
        {'id': peer.id},
      );
      if (!_isCurrent(generation)) return '';
      await sendTcpProbe(
        endpoint!['address']! as String,
        endpoint['port']! as int,
      );
    }
    return 'Reply matched from ${peer.name} in ${elapsed.elapsedMilliseconds} ms.';
  });

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final canStart = _isAndroid && !_busy && !_hosting;
    return Scaffold(
      appBar: AppBar(title: const Text('Connection test')),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 520),
            child: ListView(
              padding: const EdgeInsets.all(20),
              children: [
                if (!_isAndroid)
                  const Text('This connection test runs on Android.')
                else ...[
                  SegmentedButton<DeviceTransport>(
                    segments: const [
                      ButtonSegment(
                        value: DeviceTransport.wifi,
                        label: Text('Wi-Fi TCP'),
                      ),
                      ButtonSegment(
                        value: DeviceTransport.bluetooth,
                        label: Text('Bluetooth'),
                      ),
                    ],
                    selected: {_transport},
                    onSelectionChanged: canStart
                        ? (selected) => setState(() {
                            _transport = selected.single;
                            _peers = [];
                            _status = _instructions;
                          })
                        : null,
                  ),
                  const SizedBox(height: 24),
                  Semantics(
                    liveRegion: true,
                    child: Text(_status, style: theme.textTheme.titleMedium),
                  ),
                  if (_busy) ...[
                    const SizedBox(height: 12),
                    const LinearProgressIndicator(),
                  ],
                  if (_hosting) ...[
                    const SizedBox(height: 8),
                    Text('Test replies sent: $_replies'),
                  ],
                  const SizedBox(height: 16),
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      if (_hosting)
                        OutlinedButton(
                          onPressed: _stop,
                          child: const Text('Stop hosting'),
                        )
                      else ...[
                        FilledButton(
                          onPressed: canStart ? _host : null,
                          child: const Text('Host test'),
                        ),
                        OutlinedButton(
                          onPressed: canStart ? _find : null,
                          child: const Text('Find devices'),
                        ),
                      ],
                    ],
                  ),
                  const SizedBox(height: 8),
                  for (final peer in _peers)
                    ListTile(
                      contentPadding: EdgeInsets.zero,
                      title: Text(peer.name),
                      trailing: const Icon(Icons.arrow_forward_rounded),
                      enabled: canStart,
                      onTap: canStart ? () => _test(peer) : null,
                    ),
                ],
              ],
            ),
          ),
        ),
      ),
    );
  }
}
