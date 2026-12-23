import 'package:file_picker/file_picker.dart';
import 'package:intl/intl.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/bill_import_service.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/icon_registry.dart';

/// 微信 / 支付宝官方账单导入与预览确认页
class BillImportPage extends StatefulWidget {
  const BillImportPage({
    super.key,
    required this.controller,
  });

  final LedgerController controller;

  @override
  State<BillImportPage> createState() => _BillImportPageState();
}

enum _PreviewFilter { all, selectedOnly, duplicatesOnly }

class _BillImportPageState extends State<BillImportPage> {
  BillImportPreview? _preview;
  _PreviewFilter _filter = _PreviewFilter.all;
  bool _loading = false;
  bool _importing = false;

  Future<void> _pickAndParseFile() async {
    setState(() => _loading = true);
    try {
      final files = await FilePicker.pickFiles(
        dialogTitle: '选择微信或支付宝官方账单（CSV / XLSX）',
        type: FileType.custom,
        allowedExtensions: ['csv', 'xlsx'],
      );
      if (files.isEmpty || !mounted) return;

      final file = files.first;
      final bytes = await file.readAsBytes();
      final preview = await BillImportService.parseAndPreview(
        bytes: bytes,
        fileName: file.name,
        repository: widget.controller.repository,
      );
      if (!mounted) return;
      setState(() {
        _preview = preview;
        _filter = _PreviewFilter.all;
      });
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('解析账单失败：$e')),
        );
      }
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _editCandidateCategory(BillImportCandidate item) async {
    final cats = item.type == TransactionType.expense
        ? widget.controller.expenseCategories
        : widget.controller.incomeCategories;
    var chosenCatId = item.selectedCategoryId;
    var remember = item.rememberRule;
    var applySamePayee = item.payee.trim().isNotEmpty;

    final confirmed = await showModalBottomSheet<bool>(
      context: context,
      isScrollControlled: true,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setModalState) => SafeArea(
          child: Padding(
            padding: const EdgeInsets.fromLTRB(16, 16, 16, 20),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Text(
                  item.payee.isNotEmpty ? '修改「${item.payee}」的分类' : '修改分类',
                  style: Theme.of(ctx).textTheme.titleMedium?.copyWith(
                        fontWeight: FontWeight.w700,
                      ),
                ),
                const SizedBox(height: 12),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: cats.map((cat) {
                    return ChoiceChip(
                      avatar: Icon(
                        IconRegistry.resolve(cat.iconName),
                        size: 18,
                        color: Color(cat.colorValue),
                      ),
                      label: Text(cat.name),
                      selected: cat.id == chosenCatId,
                      onSelected: (_) =>
                          setModalState(() => chosenCatId = cat.id!),
                    );
                  }).toList(),
                ),
                if (item.payee.trim().isNotEmpty) ...[
                  const SizedBox(height: 12),
                  CheckboxListTile(
                    contentPadding: EdgeInsets.zero,
                    value: remember,
                    onChanged: (v) => setModalState(() => remember = v ?? false),
                    title: Text('记住「${item.payee}」到私人记忆本'),
                    subtitle: const Text('以后遇到同收款方自动归为此分类'),
                  ),
                  CheckboxListTile(
                    contentPadding: EdgeInsets.zero,
                    value: applySamePayee,
                    onChanged: (v) =>
                        setModalState(() => applySamePayee = v ?? false),
                    title: const Text('同步应用到本次账单中所有同名收款方'),
                  ),
                ],
                const SizedBox(height: 12),
                FilledButton(
                  onPressed: () => Navigator.of(ctx).pop(true),
                  child: const Text('确定'),
                ),
              ],
            ),
          ),
        ),
      ),
    );

    if (confirmed != true || !mounted) return;
    setState(() {
      item.selectedCategoryId = chosenCatId;
      item.rememberRule = remember;
      if (applySamePayee && item.payee.trim().isNotEmpty && _preview != null) {
        for (final other in _preview!.candidates) {
          if (other.type == item.type && other.payee == item.payee) {
            other.selectedCategoryId = chosenCatId;
            if (remember) other.rememberRule = true;
          }
        }
      }
    });
  }

  Future<void> _commitImport() async {
    final preview = _preview;
    if (preview == null || preview.selectedCount == 0) return;

    setState(() => _importing = true);
    try {
      final result = await BillImportService.commitImport(
        candidates: preview.candidates,
        repository: widget.controller.repository,
      );
      await widget.controller.refresh();
      if (!mounted) return;
      final ruleHint =
          result.savedRuleCount > 0 ? '，并记住 ${result.savedRuleCount} 条私人规则' : '';
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('成功导入 ${result.importedCount} 笔账单$ruleHint'),
        ),
      );
      Navigator.of(context).pop(true);
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('导入失败：$e')),
        );
      }
    } finally {
      if (mounted) setState(() => _importing = false);
    }
  }

  List<BillImportCandidate> _visibleCandidates(BillImportPreview preview) {
    return switch (_filter) {
      _PreviewFilter.all => preview.candidates,
      _PreviewFilter.selectedOnly =>
        preview.candidates.where((c) => c.selected).toList(),
      _PreviewFilter.duplicatesOnly => preview.candidates
          .where((c) => c.duplicateStatus != ImportDuplicateStatus.none)
          .toList(),
    };
  }

  @override
  Widget build(BuildContext context) {
    final preview = _preview;

    return Scaffold(
      appBar: AppBar(
        title: const Text('微信 / 支付宝账单导入'),
        actions: [
          if (preview != null)
            TextButton(
              onPressed: _loading ? null : _pickAndParseFile,
              child: const Text('重选文件'),
            ),
        ],
      ),
      body: _loading
          ? const Center(child: CircularProgressIndicator())
          : preview == null
              ? _buildGuideBody(context)
              : _buildPreviewBody(context, preview),
      bottomNavigationBar: preview == null
          ? null
          : SafeArea(
              child: Padding(
                padding: const EdgeInsets.fromLTRB(16, 8, 16, 12),
                child: FilledButton.icon(
                  onPressed: (_importing || preview.selectedCount == 0)
                      ? null
                      : _commitImport,
                  icon: const Icon(Icons.file_download_done_rounded),
                  label: Text(
                    _importing
                        ? '正在导入...'
                        : '一键导入已选中的 ${preview.selectedCount} 笔账单',
                  ),
                  style: FilledButton.styleFrom(
                    padding: const EdgeInsets.symmetric(vertical: 14),
                  ),
                ),
              ),
            ),
    );
  }

  Widget _buildGuideBody(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        Card(
          elevation: 0,
          color: colorScheme.primaryContainer.withValues(alpha: 0.48),
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(18),
          ),
          child: Padding(
            padding: const EdgeInsets.all(18),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Icon(
                  Icons.upload_file_rounded,
                  size: 46,
                  color: colorScheme.primary,
                ),
                const SizedBox(height: 10),
                Text(
                  '离线解析 · 自动归类 · 重复单号自动跳过',
                  textAlign: TextAlign.center,
                  style: Theme.of(context).textTheme.titleMedium?.copyWith(
                        fontWeight: FontWeight.w700,
                      ),
                ),
                const SizedBox(height: 6),
                Text(
                  '支持支付宝导出的 .csv（自动兼容 GBK/UTF-8）与微信导出的 .csv / .xlsx 官方账单文件。全程纯本机离线解析。',
                  textAlign: TextAlign.center,
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                ),
                const SizedBox(height: 16),
                FilledButton.icon(
                  onPressed: _pickAndParseFile,
                  icon: const Icon(Icons.folder_open_rounded),
                  label: const Text('选择官方账单文件（CSV / XLSX）'),
                  style: FilledButton.styleFrom(
                    padding: const EdgeInsets.symmetric(vertical: 13),
                  ),
                ),
              ],
            ),
          ),
        ),
        const SizedBox(height: 18),
        Text(
          '如何在手机上导出官方账单？',
          style: Theme.of(context).textTheme.titleSmall?.copyWith(
                fontWeight: FontWeight.w700,
              ),
        ),
        const SizedBox(height: 8),
        Card(
          elevation: 0,
          color: colorScheme.surfaceContainerLow,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(16),
          ),
          child: const Padding(
            padding: EdgeInsets.all(14),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  '微信账单导出路径',
                  style: TextStyle(fontWeight: FontWeight.w700),
                ),
                SizedBox(height: 4),
                Text(
                  '微信 → 我 → 服务 → 钱包 → 右上角「账单」→ 右上角「常见问题」→ 下载账单 → 用于个人对账 → 发送到邮箱后解压得到 .xlsx 或 .csv 文件。',
                ),
                Divider(height: 22),
                Text(
                  '支付宝账单导出路径',
                  style: TextStyle(fontWeight: FontWeight.w700),
                ),
                SizedBox(height: 4),
                Text(
                  '支付宝 → 我的 → 账单 → 右上角「...」→ 开具交易流水证明 → 用于个人对账 → 填写邮箱并解压出 .csv 文件。',
                ),
              ],
            ),
          ),
        ),
      ],
    );
  }

  Widget _buildPreviewBody(BuildContext context, BillImportPreview preview) {
    final colorScheme = Theme.of(context).colorScheme;
    final catMap = {
      for (final c in widget.controller.allCategories) c.id!: c,
    };
    final items = _visibleCandidates(preview);
    final dateFmt = DateFormat('MM-dd HH:mm');

    return ListView(
      padding: const EdgeInsets.fromLTRB(16, 10, 16, 20),
      children: [
        Card(
          elevation: 0,
          color: colorScheme.secondaryContainer.withValues(alpha: 0.45),
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(16),
          ),
          child: Padding(
            padding: const EdgeInsets.all(14),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  '已识别：${preview.platform.label}（${preview.fileName}）',
                  style: const TextStyle(fontWeight: FontWeight.w700),
                ),
                const SizedBox(height: 6),
                Text(
                  '解析到 ${preview.candidates.length} 笔有效收支 · 已勾选 ${preview.selectedCount} 笔',
                  style: Theme.of(context).textTheme.bodySmall,
                ),
                if (preview.exactDuplicateCount > 0 ||
                    preview.suspectedDuplicateCount > 0 ||
                    preview.totalSkippedNonBillCount > 0) ...[
                  const SizedBox(height: 4),
                  Text(
                    [
                      if (preview.exactDuplicateCount > 0)
                        '${preview.exactDuplicateCount} 笔已导入跳过',
                      if (preview.suspectedDuplicateCount > 0)
                        '${preview.suspectedDuplicateCount} 笔疑似与手动记录重复',
                      if (preview.skippedNeutralCount > 0)
                        '${preview.skippedNeutralCount} 笔不计收支已忽略',
                      if (preview.skippedInvalidStatusCount > 0)
                        '${preview.skippedInvalidStatusCount} 笔关闭/全额退款已忽略',
                    ].join(' · '),
                    style: Theme.of(context).textTheme.bodySmall?.copyWith(
                          color: colorScheme.onSurfaceVariant,
                        ),
                  ),
                ],
              ],
            ),
          ),
        ),
        const SizedBox(height: 10),
        Row(
          children: [
            ChoiceChip(
              label: Text('全部(${preview.candidates.length})'),
              selected: _filter == _PreviewFilter.all,
              onSelected: (_) => setState(() => _filter = _PreviewFilter.all),
            ),
            const SizedBox(width: 8),
            ChoiceChip(
              label: Text('待导入(${preview.selectedCount})'),
              selected: _filter == _PreviewFilter.selectedOnly,
              onSelected: (_) =>
                  setState(() => _filter = _PreviewFilter.selectedOnly),
            ),
            const SizedBox(width: 8),
            ChoiceChip(
              label: Text(
                '重复(${preview.exactDuplicateCount + preview.suspectedDuplicateCount})',
              ),
              selected: _filter == _PreviewFilter.duplicatesOnly,
              onSelected: (_) =>
                  setState(() => _filter = _PreviewFilter.duplicatesOnly),
            ),
          ],
        ),
        const SizedBox(height: 10),
        if (items.isEmpty)
          const Padding(
            padding: EdgeInsets.symmetric(vertical: 40),
            child: Center(child: Text('当前筛选下没有账单条目')),
          )
        else
          for (final item in items)
            Card(
              elevation: 0,
              margin: const EdgeInsets.only(bottom: 8),
              color: colorScheme.surfaceContainerLow,
              shape: RoundedRectangleBorder(
                borderRadius: BorderRadius.circular(14),
              ),
              child: Padding(
                padding: const EdgeInsets.fromLTRB(6, 8, 12, 10),
                child: Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Checkbox(
                      value: item.selected,
                      onChanged: item.duplicateStatus ==
                              ImportDuplicateStatus.exactDuplicate
                          ? null
                          : (v) => setState(() => item.selected = v ?? false),
                    ),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Row(
                            children: [
                              Expanded(
                                child: Text(
                                  item.payee.isNotEmpty ? item.payee : '未命名收款方',
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: const TextStyle(
                                    fontWeight: FontWeight.w700,
                                  ),
                                ),
                              ),
                              Text(
                                '${item.type == TransactionType.expense ? '-' : '+'}${MoneyFormat.formatYuan(item.amountCents)}',
                                style: TextStyle(
                                  fontWeight: FontWeight.w700,
                                  color: item.type == TransactionType.expense
                                      ? colorScheme.onSurface
                                      : colorScheme.primary,
                                ),
                              ),
                            ],
                          ),
                          const SizedBox(height: 3),
                          Text(
                            [
                              dateFmt.format(item.occurredAt),
                              if (item.note.isNotEmpty) item.note,
                            ].join(' · '),
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: Theme.of(context).textTheme.bodySmall,
                          ),
                          const SizedBox(height: 6),
                          Wrap(
                            spacing: 6,
                            runSpacing: 4,
                            crossAxisAlignment: WrapCrossAlignment.center,
                            children: [
                              Builder(
                                builder: (context) {
                                  final cat = catMap[item.selectedCategoryId];
                                  final color = cat != null
                                      ? Color(cat.colorValue)
                                      : colorScheme.primary;
                                  return ActionChip(
                                    visualDensity: VisualDensity.compact,
                                    avatar: Icon(
                                      cat != null
                                          ? IconRegistry.resolve(cat.iconName)
                                          : Icons.category_rounded,
                                      size: 16,
                                      color: color,
                                    ),
                                    label: Text(
                                      '${cat?.name ?? '其他'} ▾',
                                      style: const TextStyle(fontSize: 12),
                                    ),
                                    onPressed: () =>
                                        _editCandidateCategory(item),
                                  );
                                },
                              ),
                              Text(
                                item.classificationSource.label,
                                style: Theme.of(context)
                                    .textTheme
                                    .labelSmall
                                    ?.copyWith(color: colorScheme.outline),
                              ),
                              if (item.rememberRule)
                                Text(
                                  '· 将记住规则',
                                  style: Theme.of(context)
                                      .textTheme
                                      .labelSmall
                                      ?.copyWith(color: colorScheme.primary),
                                ),
                              if (item.duplicateHint != null)
                                Container(
                                  padding: const EdgeInsets.symmetric(
                                    horizontal: 6,
                                    vertical: 2,
                                  ),
                                  decoration: BoxDecoration(
                                    color: item.duplicateStatus ==
                                            ImportDuplicateStatus.exactDuplicate
                                        ? colorScheme.surfaceContainerHighest
                                        : Colors.orange.withValues(alpha: 0.2),
                                    borderRadius: BorderRadius.circular(6),
                                  ),
                                  child: Text(
                                    item.duplicateHint!,
                                    style: TextStyle(
                                      fontSize: 11,
                                      color: item.duplicateStatus ==
                                              ImportDuplicateStatus
                                                  .exactDuplicate
                                          ? colorScheme.onSurfaceVariant
                                          : Colors.orange.shade900,
                                    ),
                                  ),
                                ),
                            ],
                          ),
                        ],
                      ),
                    ),
                  ],
                ),
              ),
            ),
      ],
    );
  }
}
