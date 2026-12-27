import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:path/path.dart' as p;
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/services/temp_file_cleaner.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/pages/auto_capture_settings_page.dart';

void main() {
  group('TempFileCleaner 私有临时文件边界', () {
    late Directory tempRoot;

    setUp(() async {
      tempRoot = await Directory.systemTemp.createTemp('sifang_temp_test_');
    });

    tearDown(() async {
      if (await tempRoot.exists()) {
        await tempRoot.delete(recursive: true);
      }
    });

    test('启动清理删除遗留截图和过期导出，保护排除路径与外部无关文件', () async {
      final now = DateTime(2026, 12, 27, 12, 0);
      final oldTime = now.subtract(const Duration(hours: 30));
      final freshTime = now.subtract(const Duration(hours: 1));

      Future<File> createFile(String relPath, {DateTime? modified}) async {
        final f = File(p.join(tempRoot.path, relPath));
        await f.parent.create(recursive: true);
        await f.writeAsString('sample');
        if (modified != null) {
          await f.setLastModified(modified);
        }
        return f;
      }

      // 应被清理的遗留截图临时文件
      final staleShared = await createFile('shared_capture_1001.img');
      final stalePick = await createFile('ocr_pick_1002.img');
      final staleLab = await createFile('ocr_lab_1003.img');
      // 刚通过冷启动分享进来的截图（在排除名单中，绝不能被误删）
      final activeShared = await createFile('shared_capture_9999.img');

      // 历史根目录导出明文：一个过期（应删），一个未过期（保留）
      final oldLegacyCsv = await createFile(
        '私房记账_2026-11.csv',
        modified: oldTime,
      );
      final freshLegacyJson = await createFile(
        '私房记账备份_20261227_1130.json',
        modified: freshTime,
      );

      // 专属导出子目录：一个过期（应删），一个未过期（保留）
      final oldSubExport = await createFile(
        p.join(TempFileCleaner.exportSubDirName, '私房记账备份_old.json'),
        modified: oldTime,
      );
      final freshSubExport = await createFile(
        p.join(TempFileCleaner.exportSubDirName, '私房记账备份_new.json'),
        modified: freshTime,
      );

      // file_picker 插件缓存子目录（UUID 嵌套）：旧副本应清理且移除空目录
      final pickerOldShot = await createFile(
        p.join(TempFileCleaner.filePickerCacheSubDirName, 'uuid-1234', 'pay.png'),
        modified: oldTime,
      );
      // share_plus 插件分享缓存：过期的本应用导出应删，未过期的和无关文件保留
      final oldShareBackup = await createFile(
        p.join(TempFileCleaner.sharePlusCacheSubDirName, '私房记账备份_20261201.json'),
        modified: oldTime,
      );
      final freshShareCsv = await createFile(
        p.join(TempFileCleaner.sharePlusCacheSubDirName, '私房记账_2026-12.csv'),
        modified: freshTime,
      );
      final unrelatedShare = await createFile(
        p.join(TempFileCleaner.sharePlusCacheSubDirName, 'other.txt'),
        modified: oldTime,
      );

      // 无关文件和无关子目录：绝不可被删除
      final unrelatedImg = await createFile('user_photo.img', modified: oldTime);
      final unrelatedTxt = await createFile('other_app.txt', modified: oldTime);
      final unrelatedSub = await createFile(
        p.join('other_dir', 'shared_capture_1.img'),
        modified: oldTime,
      );

      final report = await TempFileCleaner.cleanupStaleTempFiles(
        baseTempDir: tempRoot,
        excludePaths: {activeShared.path},
        now: now,
      );

      expect(report.deletedImageCount, 4);
      expect(report.deletedExportCount, 3);
      expect(report.totalDeleted, 7);

      expect(staleShared.existsSync(), isFalse);
      expect(stalePick.existsSync(), isFalse);
      expect(staleLab.existsSync(), isFalse);
      expect(pickerOldShot.existsSync(), isFalse);
      expect(pickerOldShot.parent.existsSync(), isFalse);
      expect(oldLegacyCsv.existsSync(), isFalse);
      expect(oldSubExport.existsSync(), isFalse);
      expect(oldShareBackup.existsSync(), isFalse);

      expect(activeShared.existsSync(), isTrue);
      expect(freshLegacyJson.existsSync(), isTrue);
      expect(freshSubExport.existsSync(), isTrue);
      expect(freshShareCsv.existsSync(), isTrue);
      expect(unrelatedShare.existsSync(), isTrue);
      expect(unrelatedImg.existsSync(), isTrue);
      expect(unrelatedTxt.existsSync(), isTrue);
      expect(unrelatedSub.existsSync(), isTrue);
    });

    test('启动期间通过分享通道并发到达的新截图与活跃登记路径不会被误删', () async {
      final launchTime = DateTime(2026, 12, 27, 12, 0, 0);
      final oldShot = File(p.join(tempRoot.path, 'shared_capture_old.img'))
        ..writeAsStringSync('old');
      await oldShot.setLastModified(launchTime.subtract(const Duration(minutes: 5)));

      // 场景 1：时间戳在启动之后（刚到达的新分享，即便尚未加入 excludePaths）
      final concurrentShot = File(p.join(tempRoot.path, 'shared_capture_new.img'))
        ..writeAsStringSync('new');
      await concurrentShot.setLastModified(launchTime.add(const Duration(seconds: 1)));

      // 场景 2：时间戳早于启动但已被事件通道登记为活跃正在处理
      final trackedShot = File(p.join(tempRoot.path, 'shared_capture_active.img'))
        ..writeAsStringSync('active');
      await trackedShot.setLastModified(launchTime.subtract(const Duration(seconds: 2)));
      TempFileCleaner.trackActiveImage(trackedShot.path);
      addTearDown(() => TempFileCleaner.untrackActiveImage(trackedShot.path));

      final report = await TempFileCleaner.cleanupStaleTempFiles(
        baseTempDir: tempRoot,
        imageModifiedBefore: launchTime,
        now: launchTime.add(const Duration(seconds: 2)),
      );

      expect(report.deletedImageCount, 1);
      expect(oldShot.existsSync(), isFalse);
      expect(concurrentShot.existsSync(), isTrue);
      expect(trackedShot.existsSync(), isTrue);
    });

    test('取消分享后立即清理 sifang_exports 与 share_plus 下的本次明文副本', () async {
      final exported = await TempFileCleaner.prepareExportFile(
        fileName: '私房记账备份_20261227_1200.json',
        baseTempDir: tempRoot,
      );
      await exported.writeAsString('{"demo":true}');
      final shareCopy = File(
        p.join(
          tempRoot.path,
          TempFileCleaner.sharePlusCacheSubDirName,
          '私房记账备份_20261227_1200.json',
        ),
      );
      await shareCopy.parent.create(recursive: true);
      await shareCopy.writeAsString('{"demo":true}');

      final deleted = await TempFileCleaner.cleanupDismissedShareExport(
        exported,
        baseTempDir: tempRoot,
      );

      expect(deleted, 2);
      expect(exported.existsSync(), isFalse);
      expect(shareCopy.existsSync(), isFalse);
    });

    test('prepareExportFile 写入前清理旧导出并防御路径穿越', () async {
      final first = await TempFileCleaner.prepareExportFile(
        fileName: '私房记账备份_1.json',
        baseTempDir: tempRoot,
      );
      await first.writeAsString('{}');
      expect(first.existsSync(), isTrue);

      final second = await TempFileCleaner.prepareExportFile(
        fileName: '../evil/私房记账备份_2.json',
        baseTempDir: tempRoot,
      );
      expect(first.existsSync(), isFalse);
      expect(
        p.dirname(second.path),
        p.join(tempRoot.path, TempFileCleaner.exportSubDirName),
      );
      expect(p.basename(second.path), '私房记账备份_2.json');

      await expectLater(
        () => TempFileCleaner.prepareExportFile(
          fileName: '..',
          baseTempDir: tempRoot,
        ),
        throwsArgumentError,
      );
      await expectLater(
        () => TempFileCleaner.prepareExportFile(
          fileName: '   ',
          baseTempDir: tempRoot,
        ),
        throwsArgumentError,
      );
    });
  });

  testWidgets('离线识图完成进入记账页前即刻删除临时截图副本，不等待退出编辑页', (tester) async {
    const channel = MethodChannel(
      'io.github.thegu218.sifang_ledger/auto_capture',
    );
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'recognizeImageFile') {
        return <String, Object>{
          'text': '微信支付\n支付成功\n二食堂麻辣烫\n¥18.50',
          'elapsedMs': 42,
        };
      }
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));

    final tempDir = Directory.systemTemp.createTempSync('sifang_ocr_del_');
    addTearDown(() {
      if (tempDir.existsSync()) {
        tempDir.deleteSync(recursive: true);
      }
    });
    final imgFile = File(p.join(tempDir.path, 'shared_capture_test.img'))
      ..writeAsBytesSync([1, 2, 3, 4]);

    final controller = LedgerController(InMemoryLedgerRepository());
    await tester.runAsync(() => controller.refresh());

    late BuildContext capturedContext;
    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (ctx) {
            capturedContext = ctx;
            return const Scaffold(body: Text('宿主页'));
          },
        ),
      ),
    );
    await tester.pumpAndSettle();

    // 触发识图并打开预填记账页，但不关闭该页面
    final future = ScreenshotCaptureHelper.recognizePathAndOpenEntry(
      context: capturedContext,
      controller: controller,
      imagePath: imgFile.path,
      deleteAfterUse: true,
    );
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));

    // 此时用户仍停留在「记一笔」编辑页，但临时图片副本必须已被删除
    expect(find.text('记一笔'), findsOneWidget);
    final existedWhileEditing = imgFile.existsSync();

    // 正常退出编辑页，释放路由后再断言，避免测试提前抛错遗留未完成路由
    Navigator.of(capturedContext).pop();
    await tester.pumpAndSettle();
    await future;

    expect(
      existedWhileEditing,
      isFalse,
      reason: 'OCR 完成进入记账页时，临时截图副本应已立即删除',
    );
  });
}
