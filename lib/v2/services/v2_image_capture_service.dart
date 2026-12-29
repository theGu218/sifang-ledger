import 'dart:io';

import 'package:file_picker/file_picker.dart';
import 'package:path/path.dart' as p;
import 'package:path_provider/path_provider.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/auto_capture_bridge.dart';
import 'package:sifang_ledger/services/payment_text_parser.dart';
import 'package:sifang_ledger/services/temp_file_cleaner.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';

/// 离线选图 / 分享截图识别出的结构化草稿（绝不保留图片路径或整段屏幕原文）。
class V2CapturedImageDraft {
  const V2CapturedImageDraft({
    required this.kind,
    required this.amountCents,
    required this.payee,
    required this.platform,
    required this.source,
    this.elapsedMs = 0,
  });

  final V2TxKind kind;
  final int amountCents;
  final String payee;
  final String platform;
  final String source;
  final int elapsedMs;
}

/// 主动选图、系统分享截图与磁贴直达选图的统一协调器（免后台权限，T15）。
///
/// 隐私底线：
/// 1. 用户相册原图绝不修改或删除；
/// 2. 应用私有临时副本（`shared_capture_*.img`、`ocr_pick_*.img`、`file_picker` 缓存）
///    在 OCR 结束、失败或取消后**立即在 finally 中同步清理**，绝不拖延到记账页关闭。
class V2ImageCaptureService {
  static Future<OcrRecognitionResult> _defaultOcr(String path) =>
      AutoCaptureBridge.recognizeTextFromImageFile(path);

  /// 主动从系统相册挑选一张截图执行离线识图（原图不动，私有副本用完即删）。
  static Future<V2CapturedImageDraft?> pickAndRecognizeFromGallery({
    Future<OcrRecognitionResult> Function(String imagePath)? ocrRunner,
    Directory? tempDirOverride,
  }) async {
    String? tempCopyPath;
    try {
      final files = await FilePicker.pickFiles(
        type: FileType.image,
      );
      if (files.isEmpty) return null;
      final file = files.first;
      final bytes = await file.readAsBytes();
      if (bytes.isEmpty) return null;
      final baseTemp = tempDirOverride ?? await getTemporaryDirectory();
      final outFile = File(
        p.join(
          baseTemp.path,
          'ocr_pick_${DateTime.now().millisecondsSinceEpoch}.img',
        ),
      );
      await outFile.writeAsBytes(bytes, flush: true);
      tempCopyPath = outFile.path;
      return await recognizePrivateTempImageAndClean(
        tempImagePath: tempCopyPath,
        ocrRunner: ocrRunner,
      );
    } finally {
      if (tempCopyPath != null) {
        TempFileCleaner.safeDeleteFileSync(tempCopyPath);
      }
      await TempFileCleaner.clearFilePickerTemporaryFiles();
    }
  }

  /// 对应用私有缓存中的临时截图执行离线 OCR，并在返回前立即删除该临时副本。
  static Future<V2CapturedImageDraft?> recognizePrivateTempImageAndClean({
    required String tempImagePath,
    Future<OcrRecognitionResult> Function(String imagePath)? ocrRunner,
  }) async {
    final runner = ocrRunner ?? _defaultOcr;
    TempFileCleaner.trackActiveImage(tempImagePath);
    try {
      final ocr = await runner(tempImagePath);
      final parsed = PaymentTextParser.parse(
        ocr.rawText,
        requireSuccessSignal: false,
      );
      if (parsed == null) return null;
      return V2CapturedImageDraft(
        kind: parsed.type == TransactionType.income
            ? V2TxKind.income
            : V2TxKind.expense,
        amountCents: parsed.amountCents,
        payee: parsed.payee,
        platform: parsed.app == DetectedPaymentApp.unknown ? '' : parsed.app.code,
        source: 'ocr_image',
        elapsedMs: ocr.elapsedMs,
      );
    } finally {
      TempFileCleaner.untrackActiveImage(tempImagePath);
      TempFileCleaner.safeDeleteFileSync(tempImagePath);
    }
  }
}
