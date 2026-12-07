import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'chat_screen.dart';
import 'nearby_device.dart';
import 'wifi_conversation.dart';

typedef _Device = ({String id, String name});
typedef _Nearby = ({
  String id,
  String name,
  DeviceTransport transport,
  String? prefix,
});

enum _Phase { ready, working, receiving, connecting, compare, waiting }

enum _Mode {
  auto('Automatic'),
  wifi('Wi-Fi'),
  bluetooth('Bluetooth');

  const _Mode(this.label);
  final String label;
}

class DevicePairingScreen extends StatefulWidget {
  const DevicePairingScreen({super.key});

  @override
  State<DevicePairingScreen> createState() => _DevicePairingScreenState();
}

class _DevicePairingScreenState extends State<DevicePairingScreen>
    with WidgetsBindingObserver {
  static const _channel = MethodChannel('local_sync_chat/pairing');
  static const _instructions =
      'Tap Receive on one phone and Find phones on the other.';
  _Mode _mode = _Mode.auto;
  _Phase _phase = _Phase.ready;
  String _status = _instructions;
  String? _verificationCode;
  String? _session;
  List<_Nearby> _nearby = [];
  List<_Device> _trusted = [];
  _Device? _connected;
  final _connectedPeer = ValueNotifier<String?>(null);
  final _transport = ValueNotifier<DeviceTransport?>(null);
  final _deliveryAttempt = ValueNotifier<DeliveryAttempt?>(null);
  final _changes =
      StreamController<
        ({String peer, ConversationMessage message})
      >.broadcast();
  final _mediaChanges =
      StreamController<({String peer, bool offer})>.broadcast();
  bool _fileWindowOpen = false;
  bool _receiving = false;
  Timer? _reconnectTimer;
  _Device? _recovering;
  String? _lastWifiService;
  int _reconnectAttempts = 0;
  int _generation = 0;

  bool get _isAndroid => defaultTargetPlatform == TargetPlatform.android;
  bool get _canStart => _phase == _Phase.ready;

  @override
  void initState() {
    super.initState();
    if (!_isAndroid) return;
    WidgetsBinding.instance.addObserver(this);
    _channel.setMethodCallHandler(_handleUpdate);
    unawaited(_loadTrusted());
  }

  @override
  void dispose() {
    ++_generation;
    _reconnectTimer?.cancel();
    if (_isAndroid) {
      WidgetsBinding.instance.removeObserver(this);
      _channel.setMethodCallHandler(null);
      unawaited(_stopNative());
    }
    unawaited(_changes.close());
    unawaited(_mediaChanges.close());
    _connectedPeer.dispose();
    _transport.dispose();
    _deliveryAttempt.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.paused &&
        !_fileWindowOpen &&
        (!_canStart || _connected != null)) {
      unawaited(_cancel());
    }
  }

  bool _isCurrent(int generation) => mounted && _generation == generation;

  Future<dynamic> _handleUpdate(MethodCall call) async {
    if (!mounted || call.method != 'state') return;
    final update = Map<String, Object?>.from(call.arguments as Map);
    final peerId = update['id'] as String?;
    if (update['phase'] == 'attachment' && peerId != null) {
      _mediaChanges.add((peer: peerId, offer: update['offer'] == true));
      return;
    }
    if (update['phase'] == 'outbox') {
      if (peerId != null && _connected?.id == peerId) {
        final messageId = update['messageId'] as String?;
        _deliveryAttempt.value = messageId == null
            ? null
            : (
                peer: peerId,
                messageId: messageId,
                failed: update['status'] == 'failed',
              );
      }
      return;
    }
    if (update['phase'] == 'message' && peerId != null) {
      _changes.add((
        peer: peerId,
        message: ConversationMessage.fromMap(update['message']! as Map),
      ));
      return;
    }
    if (update['phase'] == 'disconnected') {
      final peer = _connected;
      if (peer != null && peer.id == peerId) {
        _connected = null;
        _connectedPeer.value = null;
        _transport.value = null;
        _deliveryAttempt.value = null;
        if (_mode == _Mode.auto) {
          _scheduleRecovery(peer);
        } else {
          _finish('Connection closed. Find the phone to reconnect.');
        }
      }
      return;
    }
    if (_canStart) return;
    final name = update['name'] as String? ?? 'the other phone';
    switch (update['phase']) {
      case 'handshake':
        setState(() {
          _phase = _Phase.connecting;
          _status = 'Checking the incoming device…';
        });
      case 'compare':
        setState(() {
          _phase = _Phase.compare;
          _session = update['session'] as String;
          _verificationCode = update['code'] as String;
          _status = 'Compare this code with $name.';
        });
      case 'paired' || 'reconnected':
        final isNew = update['phase'] == 'paired';
        _clearRecovery();
        _transport.value = update['transport'] == 'bluetooth'
            ? DeviceTransport.bluetooth
            : DeviceTransport.wifi;
        _connected = (id: peerId!, name: name);
        _connectedPeer.value = peerId;
        _finish('Connected to $name over ${_transport.value!.label}.');
        if (isNew) unawaited(_loadTrusted());
      case 'failed':
        final peer = _recovering;
        if (peer != null) {
          _scheduleRecovery(peer);
        } else {
          _finish(update['message'] as String? ?? 'Pairing ended. Try again.');
        }
    }
  }

  void _finish(String status) {
    ++_generation;
    setState(() {
      _phase = _Phase.ready;
      _status = status;
      _session = null;
      _verificationCode = null;
      _nearby = [];
    });
  }

  Future<void> _stopNative() async {
    try {
      await _channel.invokeMethod<void>('stop');
    } on PlatformException {
      // The Android activity also closes the active pairing session on exit.
    } on MissingPluginException {
      // The Android channel is unavailable after the engine is detached.
    }
  }

  Future<void> _cancel() async {
    _clearRecovery();
    _connected = null;
    _connectedPeer.value = null;
    _transport.value = null;
    _deliveryAttempt.value = null;
    _finish(_instructions);
    await _stopNative();
  }

  void _clearRecovery() {
    _reconnectTimer?.cancel();
    _reconnectTimer = null;
    _recovering = null;
    _reconnectAttempts = 0;
  }

  void _scheduleRecovery(_Device peer) {
    _reconnectTimer?.cancel();
    if (_reconnectAttempts == 3) {
      _clearRecovery();
      _finish('Connection closed. Find the phone to reconnect.');
      return;
    }
    _recovering = peer;
    final generation = ++_generation;
    setState(() {
      _phase = _Phase.connecting;
      _status = 'Reconnecting to ${peer.name}…';
    });
    _reconnectTimer = Timer(
      Duration(milliseconds: _receiving ? 500 : 1500),
      () => unawaited(_recover(peer, generation)),
    );
  }

  Future<void> _recover(_Device peer, int generation) async {
    if (!_isCurrent(generation)) return;
    _reconnectAttempts++;
    try {
      if (_receiving) {
        await _channel.invokeMethod<String>('receive', {
          'mode': 'auto',
          'peer': peer.id,
        });
        return;
      }
      final nearby = await _scan();
      if (!_isCurrent(generation)) return;
      final bluetooth = _matchingBluetooth(nearby, peer.id);
      for (final device in nearby) {
        if (device.transport != DeviceTransport.wifi) continue;
        if (device.id != _lastWifiService &&
            !device.name.startsWith('Local Sync Chat (${peer.name})')) {
          continue;
        }
        try {
          final endpoint = await _resolve(device);
          if (!_isCurrent(generation)) return;
          if (endpoint?['identity'] == peer.id) {
            _lastWifiService = device.id;
            await _connectWifi(endpoint!, peer: peer.id, fallback: bluetooth);
            return;
          }
        } on PlatformException {
          if (!_isCurrent(generation)) return;
        }
      }
      if (bluetooth != null) {
        await _connectBluetooth(bluetooth, peer: peer.id);
        return;
      }
    } on PlatformException {
      if (!_isCurrent(generation)) return;
    }
    if (_isCurrent(generation)) _scheduleRecovery(peer);
  }

  List<_Device> _devices(List<Map<Object?, Object?>>? input) => [
    for (final device in input ?? [])
      (id: device['id']! as String, name: device['name']! as String),
  ];

  Future<void> _loadTrusted() async {
    final generation = ++_generation;
    setState(() => _phase = _Phase.working);
    try {
      final devices = await _channel.invokeListMethod<Map<Object?, Object?>>(
        'list',
      );
      if (_isCurrent(generation)) {
        setState(() {
          _trusted = _devices(devices);
          _phase = _Phase.ready;
        });
      }
    } on PlatformException catch (error) {
      if (_isCurrent(generation)) {
        _finish(error.message ?? 'Could not load trusted devices.');
      }
    }
  }

  Future<void> _run(
    _Phase phase,
    String status,
    Future<void> Function(int generation) action,
  ) async {
    final generation = ++_generation;
    setState(() {
      _phase = phase;
      _status = status;
      _nearby = [];
    });
    try {
      await action(generation);
    } on PlatformException catch (error) {
      if (_isCurrent(generation)) {
        _finish(error.message ?? 'The pairing action failed. Try again.');
        await _stopNative();
      }
    }
  }

  Future<void> _receive() =>
      _run(_Phase.receiving, 'Starting the receiver…', (generation) async {
        _receiving = true;
        await _prepareBluetooth();
        if (!_isCurrent(generation)) return;
        final name = await _channel.invokeMethod<String>('receive', {
          'mode': _mode.name,
        });
        if (_isCurrent(generation) && _phase == _Phase.receiving) {
          setState(() => _status = 'Find $name from the other phone.');
        }
      });

  Future<void> _find() =>
      _run(_Phase.working, 'Finding nearby phones…', (generation) async {
        await _prepareBluetooth();
        if (!_isCurrent(generation)) return;
        final devices = await _scan();
        if (!_isCurrent(generation)) return;
        setState(() {
          _nearby = devices;
          _phase = _Phase.ready;
          _status = _nearby.isEmpty
              ? 'No phones found. Tap Receive on the other phone first.'
              : 'Choose the phone you want to connect with.';
        });
      });

  Future<void> _prepareBluetooth() async {
    if (_mode == _Mode.wifi) return;
    _fileWindowOpen = true;
    try {
      await _channel.invokeMethod<bool>('prepareBluetooth');
    } finally {
      _fileWindowOpen = false;
    }
  }

  Future<List<_Nearby>> _scan() async {
    final devices = await _channel.invokeListMethod<Map<Object?, Object?>>(
      'find',
      {'mode': _mode.name},
    );
    return [
      for (final device in devices ?? [])
        (
          id: device['id']! as String,
          name: device['name']! as String,
          transport: device['transport'] == 'bluetooth'
              ? DeviceTransport.bluetooth
              : DeviceTransport.wifi,
          prefix: device['prefix'] as String?,
        ),
    ];
  }

  Future<Map<String, Object?>?> _resolve(_Nearby device) =>
      _channel.invokeMapMethod<String, Object?>('resolve', {'id': device.id});

  _Nearby? _matchingBluetooth(List<_Nearby> nearby, String identity) {
    for (final phone in nearby) {
      final prefix = phone.prefix;
      if (prefix != null && identity.startsWith(prefix)) return phone;
    }
    return null;
  }

  Future<void> _connectWifi(
    Map<String, Object?> endpoint, {
    String? peer,
    _Nearby? fallback,
  }) => _channel.invokeMethod<void>('connect', {
    ...endpoint,
    'peer': ?peer,
    'fallback': ?fallback?.id,
  });

  Future<void> _connectBluetooth(_Nearby device, {String? peer}) => _channel
      .invokeMethod<void>('connectBluetooth', {'id': device.id, 'peer': ?peer});

  Future<void> _connect(_Nearby device) {
    final nearby = _nearby;
    return _run(_Phase.connecting, 'Connecting to ${device.name}…', (
      generation,
    ) async {
      _receiving = false;
      _lastWifiService = null;
      if (device.transport == DeviceTransport.bluetooth) {
        await _connectBluetooth(device);
        return;
      }
      final endpoint = await _resolve(device);
      if (!_isCurrent(generation)) return;
      final identity = endpoint?['identity'] as String?;
      if (endpoint == null || identity == null) {
        throw PlatformException(
          code: 'device',
          message: 'Find the phone again to connect.',
        );
      }
      _lastWifiService = device.id;
      await _connectWifi(
        endpoint,
        fallback: _matchingBluetooth(nearby, identity),
      );
    });
  }

  Future<void> _decide(bool approved) async {
    final session = _session;
    if (session == null || _phase != _Phase.compare) return;
    setState(() {
      _phase = _Phase.waiting;
      _status = approved
          ? 'Waiting for the other phone to confirm…'
          : 'Declining the request…';
    });
    try {
      await _channel.invokeMethod<void>('decide', {
        'session': session,
        'approved': approved,
      });
    } on PlatformException catch (error) {
      if (mounted && _session == session) {
        _finish(error.message ?? 'The pairing request ended.');
      }
    }
  }

  Future<void> _forget(_Device device) =>
      _run(_Phase.working, 'Forgetting ${device.name}…', (generation) async {
        await _channel.invokeMethod<void>('forget', {'id': device.id});
        if (!_isCurrent(generation)) return;
        _finish('Forgot ${device.name}.');
        await _loadTrusted();
      });

  void _openChat(_Device device) {
    Navigator.of(context).push(
      MaterialPageRoute<void>(
        builder: (_) => ChatScreen(
          device: NearbyDevice(
            name: device.name,
            transport: DeviceTransport.wifi,
          ),
          live: WifiConversation(
            id: device.id,
            channel: _channel,
            connectedPeer: _connectedPeer,
            connectedTransport: _transport,
            deliveryAttempt: _deliveryAttempt,
            changes: _changes.stream,
            mediaChanges: _mediaChanges.stream,
            onFileWindowChanged: (open) => _fileWindowOpen = open,
          ),
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final code = _verificationCode;
    final connected = _connected;
    return Scaffold(
      appBar: AppBar(title: const Text('Pair devices')),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 520),
            child: ListView(
              padding: const EdgeInsets.all(20),
              children: [
                if (!_isAndroid)
                  const Text('Nearby pairing is available on Android.')
                else ...[
                  Semantics(
                    liveRegion: true,
                    child: Text(_status, style: theme.textTheme.titleMedium),
                  ),
                  const SizedBox(height: 16),
                  if (_canStart && connected == null) ...[
                    DropdownButtonFormField<_Mode>(
                      initialValue: _mode,
                      decoration: const InputDecoration(
                        labelText: 'Connection',
                      ),
                      items: [
                        for (final mode in _Mode.values)
                          DropdownMenuItem(
                            value: mode,
                            child: Text(mode.label),
                          ),
                      ],
                      onChanged: (mode) {
                        if (mode == null) return;
                        setState(() {
                          _mode = mode;
                          _nearby = [];
                          _status = _instructions;
                        });
                      },
                    ),
                    const SizedBox(height: 12),
                  ],
                  if (code != null) ...[
                    DecoratedBox(
                      decoration: BoxDecoration(
                        color: theme.colorScheme.surfaceContainerHigh,
                        borderRadius: BorderRadius.circular(16),
                      ),
                      child: Padding(
                        padding: const EdgeInsets.all(20),
                        child: FittedBox(
                          fit: BoxFit.scaleDown,
                          child: Text(
                            '${code.substring(0, 4)} ${code.substring(4)}',
                            style: theme.textTheme.displaySmall?.copyWith(
                              fontFeatures: const [
                                FontFeature.tabularFigures(),
                              ],
                            ),
                          ),
                        ),
                      ),
                    ),
                    const SizedBox(height: 16),
                  ],
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      if (connected != null) ...[
                        FilledButton(
                          onPressed: () => _openChat(connected),
                          child: const Text('Open chat'),
                        ),
                        OutlinedButton(
                          onPressed: _cancel,
                          child: const Text('Disconnect'),
                        ),
                      ] else if (_canStart) ...[
                        FilledButton(
                          onPressed: _receive,
                          child: const Text('Receive'),
                        ),
                        OutlinedButton(
                          onPressed: _find,
                          child: const Text('Find phones'),
                        ),
                      ] else if (_phase == _Phase.compare) ...[
                        FilledButton(
                          onPressed: () => _decide(true),
                          child: const Text('Codes match'),
                        ),
                        OutlinedButton(
                          onPressed: () => _decide(false),
                          child: const Text('Decline'),
                        ),
                      ] else
                        OutlinedButton(
                          onPressed: _cancel,
                          child: const Text('Cancel'),
                        ),
                    ],
                  ),
                  for (final device in _nearby)
                    ListTile(
                      leading: Icon(
                        device.transport == DeviceTransport.wifi
                            ? Icons.wifi_rounded
                            : Icons.bluetooth,
                      ),
                      title: Text(device.name),
                      subtitle: Text(device.transport.label),
                      trailing: const Icon(Icons.chevron_right_rounded),
                      onTap: _canStart ? () => _connect(device) : null,
                    ),
                  const SizedBox(height: 24),
                  Text('Trusted devices', style: theme.textTheme.titleLarge),
                  if (_trusted.isEmpty)
                    const Padding(
                      padding: EdgeInsets.only(top: 8),
                      child: Text('Paired phones will appear here.'),
                    ),
                  for (final device in _trusted)
                    ListTile(
                      leading: const Icon(Icons.verified_user_outlined),
                      title: Text(device.name),
                      onTap: () => _openChat(device),
                      trailing: TextButton(
                        onPressed: _canStart && connected == null
                            ? () => _forget(device)
                            : null,
                        child: const Text('Forget'),
                      ),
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
