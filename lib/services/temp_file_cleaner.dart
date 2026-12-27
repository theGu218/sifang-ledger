import 'dart:io';

import 'package:file_picker/file_picker.dart';
import 'package:path/path.dart' as p;
import 'package:path_provider/path_provider.dart';

/// 临时文件清理结果报告。
class TempCleanupReport {
  const TempCleanupReport({
    required this.deletedImageCount,
    required this.deletedExportCount,
  });

  /// 本次删除的截图/选图插件临时文件数量。
  final int deletedImageCount;

  /// 本次删除的导出明文文件数量。
  final int deletedExportCount;

  /// 本次删除的文件总数。
  int get totalDeleted => deletedImageCount + deletedExportCount;
}

/// 私有临时文件清理器（纯本地、零联网）。
///
/// 负责及时清理本应用及所用插件在系统临时/缓存目录中产生的私有数据：
/// - 截图临时文件（shared_capture_ / ocr_pick_ / ocr_lab_ 前缀，.img 后缀）；
/// - file_picker 插件在 cache/file_picker/ 中生成的私有选图/选文件副本；
/// - 历史根目录导出明文（私房记账_*.csv、私房记账备份_*.json）；
/// - sifang_exports 子目录及 share_plus 插件缓存目录中的本应用导出明文。
///
/// 绝不触碰其他无关文件或子目录；单文件异常一律捕获跳过，保证整体稳定。
class TempFileCleaner {
  /// 导出专用子目录名。
  static const String exportSubDirName = 'sifang_exports';

  /// Android file_picker 插件默认缓存子目录名。
  static const String filePickerCacheSubDirName = 'file_picker';

  /// Android share_plus 插件默认分享缓存子目录名。
  static const String sharePlusCacheSubDirName = 'share_plus';

  /// 本应用私有截图临时文件前缀（后缀必须为 .img）。
  static const List<String> _imageTempPrefixes = <String>[
    'shared_capture_',
    'ocr_pick_',
    'ocr_lab_',
  ];

  /// 进程内正在被 OCR 处理的活跃截图路径（防止并发启动清理误删）。
  static final Set<String> _activeImagePaths = <String>{};

  /// 登记正在处理的私有临时图片路径，防止启动清理并发误删。
  static void trackActiveImage(String? filePath) {
    if (filePath == null || filePath.trim().isEmpty) return;
    _activeImagePaths.add(p.normalize(filePath));
  }

  /// 解除正在处理的私有临时图片路径登记。
  static void untrackActiveImage(String? filePath) {
    if (filePath == null || filePath.trim().isEmpty) return;
    _activeImagePaths.remove(p.normalize(filePath));
  }

  /// 判断文件名是否为本应用截图临时文件。
  static bool _isImageTempFile(String name) {
    if (!name.endsWith('.img')) return false;
    return _imageTempPrefixes.any(name.startsWith);
  }

  /// 判断文件名是否为本应用导出明文文件（用于根目录及 share_plus 缓存精准识别）。
  static bool _isAppExportFile(String name) {
    if (name.startsWith('私房记账_') && name.endsWith('.csv')) return true;
    if (name.startsWith('私房记账备份_') && name.endsWith('.json')) return true;
    return false;
  }

  /// 判断文件最后修改时间是否早于给定截止时间。
  static Future<bool> _isModifiedBefore(File file, DateTime cutoff) async {
    final stat = await file.stat();
    return stat.modified.isBefore(cutoff);
  }

  /// 获取导出专用子目录（不存在时自动创建）。
  ///
  /// [baseTempDir] 为空时使用系统临时目录（path_provider）。
  static Future<Directory> getExportDirectory({Directory? baseTempDir}) async {
    final base = baseTempDir ?? await getTemporaryDirectory();
    final dir = Directory(p.join(base.path, exportSubDirName));
    if (!await dir.exists()) {
      await dir.create(recursive: true);
    }
    return dir;
  }

  /// 同步静默安全删除单个文件（适合识图完成后的即时清理，不挂起异步队列）。
  ///
  /// 路径为 null/空、文件不存在或删除出错时返回 false，绝不抛出异常。
  static bool safeDeleteFileSync(String? filePath) {
    if (filePath == null || filePath.isEmpty) return false;
    try {
      final file = File(filePath);
      if (!file.existsSync()) return false;
      file.deleteSync();
      return true;
    } catch (_) {
      // 删除失败（被占用、权限不足等）：静默跳过，保证整体稳定。
      return false;
    }
  }

  /// 静默安全删除单个文件。
  ///
  /// 路径为 null/空、文件不存在或删除出错时返回 false，绝不抛出异常。
  static Future<bool> safeDeleteFile(String? filePath) async {
    if (filePath == null || filePath.isEmpty) return false;
    try {
      final file = File(filePath);
      if (!await file.exists()) return false;
      await file.delete();
      return true;
    } catch (_) {
      // 删除失败（被占用、权限不足等）：静默跳过，保证整体稳定。
      return false;
    }
  }

  /// 清理 file_picker 插件在应用私有缓存目录生成的临时副本（绝不触碰用户原图）。
  ///
  /// 在非支持平台或测试环境静默忽略异常。
  static Future<void> clearFilePickerTemporaryFiles() async {
    try {
      await FilePicker.clearTemporaryFiles();
    } catch (_) {
      // 测试环境或不支持平台忽略，启动清理仍会兜底扫描 cache/file_picker。
    }
  }

  /// 用户取消系统分享后，立即清理本次生成的导出文件及 share_plus 复制的明文副本。
  static Future<int> cleanupDismissedShareExport(
    File exportedFile, {
    Directory? baseTempDir,
  }) async {
    var deleted = 0;
    if (await safeDeleteFile(exportedFile.path)) {
      deleted++;
    }
    try {
      final base = baseTempDir ?? await getTemporaryDirectory();
      final shareCopy = File(
        p.join(base.path, sharePlusCacheSubDirName, p.basename(exportedFile.path)),
      );
      if (await safeDeleteFile(shareCopy.path)) {
        deleted++;
      }
    } catch (_) {
      // 获取临时目录失败时忽略
    }
    return deleted;
  }

  /// 清理本应用及插件遗留的过期临时文件。
  ///
  /// - 根目录截图临时文件：清理不在活跃/排除集合中，且（若指定了
  ///   [imageModifiedBefore]）早于该时间线的旧截图，防止并发误删刚通过分享到达的新图；
  /// - file_picker 插件缓存子目录：递归清理私有副本及变空的 UUID 子目录；
  /// - 根目录历史导出明文、sifang_exports 子目录及 share_plus 缓存中的本应用导出明文：
  ///   [clearAllExports] 为 true，或最后修改时间早于 [now] 减去 [exportMaxAge] 时清理。
  ///
  /// 绝不删除其他无关文件或子目录；单文件删除异常时捕获跳过。
  static Future<TempCleanupReport> cleanupStaleTempFiles({
    Directory? baseTempDir,
    Duration exportMaxAge = const Duration(hours: 24),
    bool clearAllExports = false,
    Set<String> excludePaths = const {},
    DateTime? imageModifiedBefore,
    DateTime? now,
  }) async {
    final base = baseTempDir ?? await getTemporaryDirectory();
    final currentNow = now ?? DateTime.now();
    final exportCutoff = currentNow.subtract(exportMaxAge);
    final normalizedExcludes = <String>{
      ..._activeImagePaths,
      ...excludePaths.where((path) => path.trim().isNotEmpty).map(p.normalize),
    };
    var deletedImageCount = 0;
    var deletedExportCount = 0;

    bool isProtected(String filePath) {
      final normalized = p.normalize(filePath);
      return normalizedExcludes.contains(normalized) ||
          _activeImagePaths.contains(normalized);
    }

    Future<bool> canDeleteStaleImage(File file) async {
      if (isProtected(file.path)) return false;
      if (imageModifiedBefore == null) return true;
      return _isModifiedBefore(file, imageModifiedBefore);
    }

    // 1) 临时目录根：截图临时文件 + 历史导出明文。
    try {
      await for (final entity in base.list(followLinks: false)) {
        if (entity is! File) continue; // 子目录与其他类型一律不动。
        if (isProtected(entity.path)) continue;
        final name = p.basename(entity.path);
        try {
          if (_isImageTempFile(name)) {
            if (await canDeleteStaleImage(entity)) {
              await entity.delete();
              deletedImageCount++;
            }
          } else if (_isAppExportFile(name) &&
              (clearAllExports ||
                  await _isModifiedBefore(entity, exportCutoff))) {
            await entity.delete();
            deletedExportCount++;
          }
        } catch (_) {
          // 单文件删除失败：跳过，继续处理其余文件。
        }
      }
    } catch (_) {
      // 目录不存在或无法读取：本轮清理中止，不影响应用运行。
    }

    // 2) file_picker 插件缓存子目录（cache/file_picker/<UUID>/...）：清理插件留下的私有副本。
    final pickerDir = Directory(p.join(base.path, filePickerCacheSubDirName));
    deletedImageCount += await _cleanupFilePickerDir(
      pickerDir,
      canDelete: canDeleteStaleImage,
    );

    // 3) sifang_exports 子目录：其中文件均为本应用产生的导出。
    final exportDir = Directory(p.join(base.path, exportSubDirName));
    try {
      await for (final entity in exportDir.list(followLinks: false)) {
        if (entity is! File) continue;
        if (isProtected(entity.path)) continue;
        try {
          if (clearAllExports ||
              await _isModifiedBefore(entity, exportCutoff)) {
            await entity.delete();
            deletedExportCount++;
          }
        } catch (_) {
          // 单文件删除失败：跳过，继续处理其余文件。
        }
      }
    } catch (_) {
      // 子目录不存在或无法读取：视为无可清理内容。
    }

    // 4) share_plus 插件分享缓存子目录：仅清理匹配本应用导出命名且已过期的明文副本。
    final shareDir = Directory(p.join(base.path, sharePlusCacheSubDirName));
    try {
      await for (final entity in shareDir.list(followLinks: false)) {
        if (entity is! File) continue;
        if (isProtected(entity.path)) continue;
        final name = p.basename(entity.path);
        if (!_isAppExportFile(name)) continue;
        try {
          if (clearAllExports ||
              await _isModifiedBefore(entity, exportCutoff)) {
            await entity.delete();
            deletedExportCount++;
          }
        } catch (_) {
          // 单文件删除失败：跳过。
        }
      }
    } catch (_) {
      // share_plus 目录不存在时忽略。
    }

    return TempCleanupReport(
      deletedImageCount: deletedImageCount,
      deletedExportCount: deletedExportCount,
    );
  }

  /// 递归清理 file_picker 缓存目录中的旧私有副本，并顺手移除变空的子目录。
  static Future<int> _cleanupFilePickerDir(
    Directory dir, {
    required Future<bool> Function(File file) canDelete,
  }) async {
    var deleted = 0;
    try {
      if (!await dir.exists()) return 0;
      await for (final entity in dir.list(followLinks: false)) {
        if (entity is File) {
          try {
            if (await canDelete(entity)) {
              await entity.delete();
              deleted++;
            }
          } catch (_) {
            // 忽略单文件删除异常
          }
        } else if (entity is Directory) {
          deleted += await _cleanupFilePickerDir(entity, canDelete: canDelete);
          try {
            if (await entity.list(followLinks: false).isEmpty) {
              await entity.delete();
            }
          } catch (_) {
            // 非空或无法删除时忽略
          }
        }
      }
    } catch (_) {
      // 目录不存在或无法访问时忽略
    }
    return deleted;
  }

  /// 在 sifang_exports 目录中准备一个新的导出文件（不写入内容）。
  ///
  /// [cleanPreviousExports] 为 true 时，先清空子目录内所有历史旧导出，
  /// 确保临时区最多只保留一份导出明文。
  /// 对 [fileName] 只取 basename 防止路径穿越；为空或非法目录名时抛出 [ArgumentError]。
  static Future<File> prepareExportFile({
    required String fileName,
    Directory? baseTempDir,
    bool cleanPreviousExports = true,
  }) async {
    final trimmed = fileName.trim();
    final baseName = p.basename(trimmed);
    if (baseName.trim().isEmpty || baseName == '.' || baseName == '..') {
      throw ArgumentError.value(fileName, 'fileName', '导出文件名不能为空或非法路径');
    }
    final exportDir = await getExportDirectory(baseTempDir: baseTempDir);
    if (cleanPreviousExports) {
      try {
        await for (final entity in exportDir.list(followLinks: false)) {
          if (entity is! File) continue;
          try {
            await entity.delete();
          } catch (_) {
            // 单个旧导出删除失败：跳过，不影响新文件创建。
          }
        }
      } catch (_) {
        // 子目录无法读取：跳过清理，继续创建新文件。
      }
    }
    return File(p.join(exportDir.path, baseName));
  }
}
