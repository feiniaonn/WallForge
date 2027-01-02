import 'dart:ui' as ui;

import 'package:material_ui/material_ui.dart';

import 'services/bridge.dart';

/// 与详情页作品标签同款的圆角灰色小按钮，里面是圆形 Steam 图标（深色圆底 + 白色活塞标志）。
/// 点击用系统浏览器打开当前作品的 Steam 创意工坊页面。
class SteamWorkshopButton extends StatelessWidget {
  const SteamWorkshopButton({super.key, required this.itemId});
  final String itemId;

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    return Tooltip(
      message: '在 Steam 创意工坊查看评论',
      child: Material(
        color: colors.surfaceContainerHigh,
        borderRadius: BorderRadius.circular(8),
        clipBehavior: Clip.antiAlias,
        child: InkWell(
          onTap: () => command(context, 'openWorkshopPage', {'id': itemId}),
          child: const Padding(
            padding: EdgeInsets.symmetric(horizontal: 7, vertical: 3),
            child: SizedBox(
              width: 22,
              height: 22,
              child: CustomPaint(painter: _SteamLogoPainter()),
            ),
          ),
        ),
      ),
    );
  }
}

/// Steam 官方标志（Simple Icons 的 steam 图标路径，24×24 坐标系）：
/// 路径本身是「圆盘减去活塞形状」，用 Path.combine 求出补集（活塞）后，
/// 在圆角方块背景上分别绘制深色圆盘与白色活塞，圆周与内部边缘都直接抗锯齿。
class _SteamLogoPainter extends CustomPainter {
  const _SteamLogoPainter();

  static const _badge = Color(0xFF171A21);

  static final Path _disc = Path()
    ..addOval(Rect.fromCircle(center: const Offset(11.989, 12), radius: 12));

  static final Path _glyph = Path()
      ..moveTo(11.979, 0)
      ..cubicTo(5.678, 0, 0.511, 4.86, 0.022, 11.037)
      ..lineTo(6.454, 13.695)
      ..cubicTo(6.999, 13.324, 7.657, 13.105, 8.366, 13.105)
      ..cubicTo(8.429, 13.105, 8.491, 13.109, 8.554, 13.111)
      ..lineTo(11.415, 8.969)
      ..lineTo(11.415, 8.91)
      ..cubicTo(11.415, 6.415, 13.443, 4.386, 15.939, 4.386)
      ..cubicTo(18.433, 4.386, 20.463, 6.417, 20.463, 8.913)
      ..cubicTo(20.463, 11.409, 18.433, 13.438, 15.939, 13.438)
      ..lineTo(15.834, 13.438)
      ..lineTo(11.758, 16.349)
      ..cubicTo(11.758, 16.401, 11.762, 16.454, 11.762, 16.508)
      ..cubicTo(11.762, 18.383, 10.247, 19.904, 8.372, 19.904)
      ..cubicTo(6.737, 19.904, 5.356, 18.731, 5.041, 17.177)
      ..lineTo(0.436, 15.27)
      ..cubicTo(1.862, 20.307, 6.486, 24, 11.979, 24)
      ..cubicTo(18.606, 24, 23.978, 18.627, 23.978, 12)
      ..cubicTo(23.978, 5.373, 18.605, 0, 11.979, 0)
      ..close()
      ..moveTo(7.54, 18.21)
      ..lineTo(6.067, 17.6)
      ..cubicTo(6.329, 18.143, 6.781, 18.599, 7.381, 18.85)
      ..cubicTo(8.678, 19.389, 10.174, 18.774, 10.713, 17.475)
      ..cubicTo(10.976, 16.845, 10.977, 16.156, 10.718, 15.526)
      ..cubicTo(10.459, 14.896, 9.968, 14.405, 9.341, 14.143)
      ..cubicTo(8.717, 13.883, 8.051, 13.894, 7.463, 14.113)
      ..lineTo(8.986, 14.743)
      ..cubicTo(9.942, 15.143, 10.395, 16.243, 9.995, 17.198)
      ..cubicTo(9.598, 18.155, 8.498, 18.608, 7.541, 18.21)
      ..lineTo(7.54, 18.21)
      ..close()
      ..moveTo(18.955, 8.907)
      ..cubicTo(18.955, 7.245, 17.602, 5.892, 15.94, 5.892)
      ..cubicTo(14.275, 5.892, 12.925, 7.245, 12.925, 8.907)
      ..cubicTo(12.925, 10.572, 14.275, 11.922, 15.94, 11.922)
      ..cubicTo(17.603, 11.922, 18.955, 10.572, 18.955, 8.907)
      ..close()
      ..moveTo(13.682, 8.902)
      ..cubicTo(13.682, 7.65, 14.695, 6.636, 15.947, 6.636)
      ..cubicTo(17.196, 6.636, 18.213, 7.65, 18.213, 8.902)
      ..cubicTo(18.213, 10.153, 17.196, 11.167, 15.947, 11.167)
      ..cubicTo(14.694, 11.167, 13.682, 10.153, 13.682, 8.902)
      ..close();

  static final Path _piston = ui.Path.combine(
    ui.PathOperation.difference,
    _disc,
    _glyph,
  );

  @override
  void paint(Canvas canvas, Size size) {
    final scale = size.width / 24;
    canvas.save();
    canvas.scale(scale);
    canvas.drawPath(_disc, Paint()..color = _badge);
    canvas.drawPath(_piston, Paint()..color = Colors.white);
    canvas.restore();
  }

  @override
  bool shouldRepaint(covariant _SteamLogoPainter oldDelegate) => false;
}
