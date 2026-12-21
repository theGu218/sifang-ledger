import 'package:material_ui/material_ui.dart';

/// 顶部月份切换器（支持上一月、下一月与点击回到本月）
class MonthSwitcher extends StatelessWidget {
  const MonthSwitcher({
    super.key,
    required this.year,
    required this.month,
    required this.onPrevious,
    required this.onNext,
    required this.onJumpToCurrent,
  });

  final int year;
  final int month;
  final VoidCallback onPrevious;
  final VoidCallback onNext;
  final VoidCallback onJumpToCurrent;

  @override
  Widget build(BuildContext context) {
    final now = DateTime.now();
    final isCurrentMonth = year == now.year && month == now.month;

    return Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        IconButton(
          tooltip: '上个月',
          icon: const Icon(Icons.chevron_left_rounded),
          onPressed: onPrevious,
        ),
        InkWell(
          borderRadius: BorderRadius.circular(20),
          onTap: isCurrentMonth ? null : onJumpToCurrent,
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                Text(
                  '$year年${month.toString().padLeft(2, '0')}月',
                  style: Theme.of(context).textTheme.titleMedium?.copyWith(
                        fontWeight: FontWeight.w700,
                      ),
                ),
                if (!isCurrentMonth) ...[
                  const SizedBox(width: 6),
                  Container(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 6,
                      vertical: 2,
                    ),
                    decoration: BoxDecoration(
                      color: Theme.of(context).colorScheme.primaryContainer,
                      borderRadius: BorderRadius.circular(8),
                    ),
                    child: Text(
                      '回本月',
                      style: Theme.of(context).textTheme.labelSmall?.copyWith(
                            color: Theme.of(context)
                                .colorScheme
                                .onPrimaryContainer,
                          ),
                    ),
                  ),
                ],
              ],
            ),
          ),
        ),
        IconButton(
          tooltip: '下个月',
          icon: const Icon(Icons.chevron_right_rounded),
          onPressed: onNext,
        ),
      ],
    );
  }
}
