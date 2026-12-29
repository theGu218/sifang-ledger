import 'dart:async';

import 'package:flutter/services.dart';

/// 悬浮确认弹窗模式（用户可在设置页自由切换）
enum AutoPopupMode {
  countdown('countdown', '倒计时自动保存'),
  manualConfirm('manual', '手动点击确认');

  const AutoPopupMode(this.code, this.label);

  final String code;
  final String label;

  static AutoPopupMode fromCode(String? code) {
    return AutoPopupMode.values.firstWhere(
      (m) => m.code == code,
      orElse: () => AutoPopupMode.countdown,
    );
  }
}

/// 自动记账当前权限与开关状态快照
class AutoCaptureStatus {
  const AutoCaptureStatus({
    required this.supported,
    required this.enabled,
    required this.accessibilityEnabled,
    required this.overlayPermissionGranted,
    required this.ignoringBatteryOptimizations,
    required this.popupMode,
    required this.countdownSeconds,
    required this.androidSdkInt,
    this.windowCapture = false,
  });

  final bool supported;
  final bool enabled;
  final bool accessibilityEnabled;
  final bool overlayPermissionGranted;
  final bool ignoringBatteryOptimizations;
  final AutoPopupMode popupMode;
  final int countdownSeconds;
  final int androidSdkInt;
  final bool windowCapture;

  bool get isReadyForAutoCapture =>
      supported &&
      enabled &&
      accessibilityEnabled &&
      overlayPermissionGranted;

  static const AutoCaptureStatus unsupported = AutoCaptureStatus(
    supported: false,
    enabled: false,
    accessibilityEnabled: false,
    overlayPermissionGranted: false,
    ignoringBatteryOptimizations: false,
    popupMode: AutoPopupMode.countdown,
    countdownSeconds: 5,
    androidSdkInt: 0,
  );

  factory AutoCaptureStatus.fromMap(Map<Object?, Object?> map) {
    return AutoCaptureStatus(
      supported: (map['supported'] as bool?) ?? true,
      enabled: (map['enabled'] as bool?) ?? false,
      accessibilityEnabled: (map['accessibilityEnabled'] as bool?) ?? false,
      overlayPermissionGranted:
          (map['overlayPermissionGranted'] as bool?) ?? false,
      ignoringBatteryOptimizations:
          (map['ignoringBatteryOptimizations'] as bool?) ?? false,
      popupMode: AutoPopupMode.fromCode(map['popupMode'] as String?),
      countdownSeconds: (map['countdownSeconds'] as int?) ?? 5,
      androidSdkInt: (map['androidSdkInt'] as int?) ?? 0,
      windowCapture: map['windowCapture'] == true,
    );
  }
}

/// 离线截图 OCR 识别返回结果
class OcrRecognitionResult {
  const OcrRecognitionResult({
    required this.rawText,
    this.elapsedMs = 0,
  });

  final String rawText;
  final int elapsedMs;
}

/// Flutter 与 Android 原生自动记账引擎的通信桥接层
class AutoCaptureBridge {
  static const MethodChannel _channel = MethodChannel(
    'io.github.thegu218.sifang_ledger/auto_capture',
  );

  static StreamController<String>? _sharedImageController;
  static StreamController<void>? _quickPickImageController;
  static bool _handlerRegistered = false;

  /// 当用户通过系统“分享截图 -> 私房记账”打开应用时，推送临时截图路径。
  static Stream<String> get onSharedImagePath {
    _ensureHandler();
    _sharedImageController ??= StreamController<String>.broadcast();
    return _sharedImageController!.stream;
  }

  /// 当用户通过通知栏快捷磁贴（未开无障碍时）拉起应用时，通知直达相册选图识图。
  static Stream<void> get onQuickPickImage {
    _ensureHandler();
    _quickPickImageController ??= StreamController<void>.broadcast();
    return _quickPickImageController!.stream;
  }

  static void _ensureHandler() {
    if (_handlerRegistered) return;
    _handlerRegistered = true;
    _channel.setMethodCallHandler((call) async {
      if (call.method == 'onSharedImage' && call.arguments is String) {
        _sharedImageController?.add(call.arguments as String);
      } else if (call.method == 'onQuickPickImage') {
        _quickPickImageController?.add(null);
      }
    });
  }

  /// 将 Flutter 侧正在使用的 SQLite 数据库绝对路径同步给原生层（确保悬浮窗直写同一个库）
  static Future<void> syncDatabasePath(String dbPath) async {
    try {
      await _channel.invokeMethod<void>('syncDatabasePath', {'dbPath': dbPath});
    } on MissingPluginException {
      // 非 Android 平台或测试环境静默忽略
    }
  }

  /// 读取冷启动时由系统“分享截图 -> 私房记账”带来的待处理图片路径（读后即清）
  static Future<String?> consumePendingSharedImage() async {
    try {
      return await _channel.invokeMethod<String>('consumePendingSharedImage');
    } on MissingPluginException {
      return null;
    }
  }

  /// 读取冷启动时由通知栏快捷磁贴带来的“直达相册选图”标记（读后即清）
  static Future<bool> consumePendingQuickPickImage() async {
    try {
      return await _channel.invokeMethod<bool>('consumePendingQuickPickImage') ??
          false;
    } on MissingPluginException {
      return false;
    }
  }

  /// 获取权限、总开关与双模式弹窗配置状态
  static Future<AutoCaptureStatus> getStatus() async {
    try {
      final raw = await _channel.invokeMethod<Map<Object?, Object?>>('getStatus');
      if (raw == null) return AutoCaptureStatus.unsupported;
      return AutoCaptureStatus.fromMap(raw);
    } catch (_) {
      return AutoCaptureStatus.unsupported;
    }
  }

  /// 只传本次修改的设置。页面识别和后台截屏独立授权。
  static Future<void> updateSettings({
    bool? enabled,
    bool? windowCapture,
    AutoPopupMode? popupMode,
    int? countdownSeconds,
  }) async {
    try {
      await _channel.invokeMethod<void>('updateSettings', {
        'enabled': ?enabled,
        'windowCapture': ?windowCapture,
        if (popupMode != null) 'popupMode': popupMode.code,
        'countdownSeconds': ?countdownSeconds,
      });
    } on MissingPluginException {
      // 忽略
    }
  }

  static Future<void> openAccessibilitySettings() async {
    try {
      await _channel.invokeMethod<void>('openAccessibilitySettings');
    } on MissingPluginException {
      // 忽略
    }
  }

  static Future<void> openOverlaySettings() async {
    try {
      await _channel.invokeMethod<void>('openOverlaySettings');
    } on MissingPluginException {
      // 忽略
    }
  }

  static Future<void> requestIgnoreBatteryOptimizations() async {
    try {
      await _channel.invokeMethod<void>('requestIgnoreBatteryOptimizations');
    } on MissingPluginException {
      // 忽略
    }
  }

  /// 用示例数据体验悬浮窗，不读取账本，也不保存交易或分类规则。
  static Future<bool> showTestOverlay({
    required String platformCode,
    required int amountCents,
    required String payee,
  }) async {
    try {
      final ok = await _channel.invokeMethod<bool>('showTestOverlay', {
        'platform': platformCode,
        'amountCents': amountCents,
        'payee': payee,
      });
      return ok ?? false;
    } on MissingPluginException {
      return false;
    }
  }

  /// 对本地图片路径执行内置离线中文 OCR 文字识别（纯离线不联网）
  static Future<OcrRecognitionResult> recognizeTextFromImageFile(
    String imagePath,
  ) async {
    final raw = await _channel.invokeMethod<Map<Object?, Object?>>(
      'recognizeImageFile',
      {'path': imagePath},
    );
    if (raw == null) {
      return const OcrRecognitionResult(rawText: '');
    }
    return OcrRecognitionResult(
      rawText: (raw['text'] as String?) ?? '',
      elapsedMs: (raw['elapsedMs'] as int?) ?? 0,
    );
  }

  /// 获取最近内存中的本地识别诊断日志（便于真机排查，不写磁盘不上传）
  static Future<List<String>> getDiagnosticLogs() async {
    try {
      final list = await _channel.invokeMethod<List<Object?>>('getDiagnosticLogs');
      return list?.whereType<String>().toList() ?? const [];
    } catch (_) {
      return const [];
    }
  }

  static Future<void> clearDiagnosticLogs() async {
    try {
      await _channel.invokeMethod<void>('clearDiagnosticLogs');
    } on MissingPluginException {
      // 忽略
    }
  }
}
