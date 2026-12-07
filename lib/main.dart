import 'package:flutter/material.dart';

import 'nearby_devices_screen.dart';

void main() => runApp(const LocalSyncChatApp());

class LocalSyncChatApp extends StatelessWidget {
  const LocalSyncChatApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Local Sync Chat',
      debugShowCheckedModeBanner: false,
      theme: _lightTheme,
      darkTheme: _darkTheme,
      home: const NearbyDevicesScreen(),
    );
  }
}

final _lightTheme = _buildTheme(Brightness.light);
final _darkTheme = _buildTheme(Brightness.dark);

ThemeData _buildTheme(Brightness brightness) => ThemeData(
  colorScheme: ColorScheme.fromSeed(
    seedColor: const Color(0xFF236157),
    brightness: brightness,
  ),
  appBarTheme: const AppBarThemeData(centerTitle: false),
);
