enum DeviceTransport {
  wifi('Wi-Fi'),
  bluetooth('Bluetooth');

  const DeviceTransport(this.label);

  final String label;
}

class NearbyDevice {
  const NearbyDevice({required this.name, required this.transport});

  final String name;
  final DeviceTransport transport;
}
