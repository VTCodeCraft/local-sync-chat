import 'package:flutter/material.dart';

import 'connection_test_screen.dart';
import 'device_pairing_screen.dart';
import 'nearby_device.dart';
import 'pair_device_screen.dart';

const _sampleDevices = [
  NearbyDevice(name: 'Alex’s Pixel', transport: DeviceTransport.wifi),
  NearbyDevice(name: 'Sam’s Galaxy', transport: DeviceTransport.bluetooth),
];

class NearbyDevicesScreen extends StatelessWidget {
  const NearbyDevicesScreen({super.key});

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;

    return Scaffold(
      appBar: AppBar(title: const Text('Local Sync Chat')),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 520),
            child: ListView(
              padding: const EdgeInsets.fromLTRB(20, 24, 20, 20),
              children: [
                Text('Nearby devices', style: theme.textTheme.headlineMedium),
                const SizedBox(height: 16),
                Align(
                  alignment: AlignmentDirectional.centerStart,
                  child: FilledButton.icon(
                    onPressed: () => Navigator.of(context).push(
                      MaterialPageRoute<void>(
                        builder: (_) => const DevicePairingScreen(),
                      ),
                    ),
                    icon: const Icon(Icons.devices_rounded),
                    label: const Text('Pair devices'),
                  ),
                ),
                const SizedBox(height: 16),
                const SizedBox(height: 8),
                Text(
                  'Choose a sample device to try pairing.',
                  style: theme.textTheme.bodyMedium?.copyWith(
                    color: colors.onSurfaceVariant,
                  ),
                ),
                const SizedBox(height: 24),
                for (final device in _sampleDevices)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 10),
                    child: Material(
                      color: colors.surfaceContainerLow,
                      shape: RoundedRectangleBorder(
                        borderRadius: BorderRadius.circular(16),
                        side: BorderSide(color: colors.outlineVariant),
                      ),
                      clipBehavior: Clip.antiAlias,
                      child: ListTile(
                        contentPadding: const EdgeInsets.symmetric(
                          horizontal: 16,
                          vertical: 8,
                        ),
                        leading: CircleAvatar(
                          backgroundColor: colors.secondaryContainer,
                          foregroundColor: colors.onSecondaryContainer,
                          child: Icon(switch (device.transport) {
                            DeviceTransport.wifi => Icons.wifi_rounded,
                            DeviceTransport.bluetooth =>
                              Icons.bluetooth_rounded,
                          }),
                        ),
                        title: Text(device.name),
                        subtitle: Text(device.transport.label),
                        trailing: const Icon(Icons.chevron_right_rounded),
                        onTap: () => Navigator.of(context).push(
                          MaterialPageRoute<void>(
                            builder: (_) => PairDeviceScreen(device: device),
                          ),
                        ),
                      ),
                    ),
                  ),
                Align(
                  alignment: AlignmentDirectional.centerStart,
                  child: TextButton.icon(
                    onPressed: () => Navigator.of(context).push(
                      MaterialPageRoute<void>(
                        builder: (_) => const ConnectionTestScreen(),
                      ),
                    ),
                    icon: const Icon(Icons.cable_rounded),
                    label: const Text('Connection test'),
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
