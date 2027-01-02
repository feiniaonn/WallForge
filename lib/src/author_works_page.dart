import 'dart:async';
import 'dart:math' as math;

import 'package:dio/dio.dart';
import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import 'cover.dart';
import 'layout_settings.dart';
import 'models/workshop_item.dart';
import 'services/bridge.dart';
import 'services/workshop_repository.dart';
import 'subscription_button.dart';
import 'theme.dart';

class AuthorWorksPage extends StatefulWidget {
  const AuthorWorksPage({
    super.key,
    required this.authorId,
    required this.authorName,
    required this.repo,
    required this.openItem,
  });

  final String authorId;
  final String authorName;
  final WorkshopRepository repo;
  final ValueChanged<WorkshopItem> openItem;

  @override
  State<AuthorWorksPage> createState() => _AuthorWorksPageState();
}

class _AuthorWorksPageState extends State<AuthorWorksPage> {
  final search = TextEditingController();
  final scroll = ScrollController();
  final items = <WorkshopItem>[];
  CancelToken? activeToken;
  int page = 1;
  int pages = 1;
  bool continueOnWeb = false;
  bool loading = false;
  String? error;
  String query = '';
  Set<String> downloaded = {};
  final subscribed = <String, bool>{};
  late final StreamSubscription<SubscriptionChange> changes;

  bool get _canCheckSubscriptions => ownershipBlock(snapshot.value) == null;

  @override
  void initState() {
    super.initState();
    scroll.addListener(checkMore);
    snapshot.addListener(_onSnapshot);
    libraryRevision.addListener(_loadLibrary);
    changes = subscriptionChanges.listen(_onSubscriptionChange);
    _loadLibrary();
    loadMore();
  }

  @override
  void dispose() {
    scroll
      ..removeListener(checkMore)
      ..dispose();
    search.dispose();
    snapshot.removeListener(_onSnapshot);
    libraryRevision.removeListener(_loadLibrary);
    changes.cancel();
    activeToken?.cancel();
    super.dispose();
  }

  Future<void> _loadLibrary() async {
    try {
      final rows = await library();
      if (!mounted) return;
      setState(() => downloaded = {for (final row in rows) '${row['id']}'});
    } on PlatformException {
      // 读取本地库失败只是不显示「已下载」角标，不影响作品列表。
    }
  }

  void _onSubscriptionChange(SubscriptionChange change) {
    if (!mounted) return;
    setState(() => subscribed[change.id] = change.subscribed);
  }

  void _onSnapshot() {
    if (!mounted || !_canCheckSubscriptions) return;
    if (items.every((item) => subscribed.containsKey(item.id))) return;
    unawaited(_loadSubscriptionStatus());
  }

  bool _matches(WorkshopItem item) =>
      query.isEmpty ||
      item.title.toLowerCase().contains(query) ||
      item.id.contains(query);

  List<WorkshopItem> get _visible =>
      query.isEmpty ? items : items.where(_matches).toList();

  void _filter() {
    final value = search.text.trim().toLowerCase();
    setState(() => query = value);
    if (scroll.hasClients) scroll.jumpTo(0);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) checkMore();
    });
  }

  void checkMore() {
    if (scroll.hasClients && scroll.position.extentAfter < 500) loadMore();
  }

  Future<void> loadMore() async {
    if (loading || page > pages) return;
    final requestedPage = page;
    final continuedOnWeb = continueOnWeb;
    setState(() {
      loading = true;
      error = null;
    });
    final token = CancelToken();
    activeToken = token;
    try {
      final result = await widget.repo.authorFiles(
        widget.authorId,
        requestedPage,
        token,
        continueOnWeb: continuedOnWeb,
      );
      if (!mounted || token.isCancelled) return;
      final restartedOnWeb =
          result.incomplete && !continuedOnWeb && requestedPage > 1;
      final known = items.map((item) => item.id).toSet();
      setState(() {
        if (restartedOnWeb) {
          items.clear();
          known.clear();
        }
        items.addAll(result.items.where((item) => known.add(item.id)));
        pages = result.pages;
        continueOnWeb = result.incomplete;
        page = restartedOnWeb ? 2 : requestedPage + 1;
      });
      unawaited(_loadSubscriptionStatus());
      if (page <= pages) {
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (mounted) checkMore();
        });
      }
    } on Exception catch (cause) {
      if (mounted && !token.isCancelled) setState(() => error = '$cause');
    } finally {
      if (identical(activeToken, token)) activeToken = null;
      if (mounted) setState(() => loading = false);
    }
  }

  Future<void> _refresh() async {
    activeToken?.cancel();
    activeToken = null;
    items.clear();
    subscribed.clear();
    page = 1;
    pages = 1;
    continueOnWeb = false;
    error = null;
    if (scroll.hasClients) scroll.jumpTo(0);
    await loadMore();
  }

  Future<void> _loadSubscriptionStatus() async {
    if (!_canCheckSubscriptions) return;
    final ids = items
        .map((item) => item.id)
        .where((id) => !subscribed.containsKey(id))
        .toList();
    for (var i = 0; i < ids.length; i += 100) {
      final batch = ids.sublist(i, math.min(i + 100, ids.length));
      try {
        final result = await channel.invokeMapMethod<String, dynamic>(
          'workshopSubscriptionStatuses',
          {'ids': batch},
        );
        if (!mounted || result == null) return;
        setState(() {
          for (final entry in result.entries) {
            if (entry.value is bool) {
              subscribed[entry.key] = entry.value as bool;
            }
          }
        });
      } on Exception {
        // 订阅状态角标失败不影响作品列表，下次翻页会再试。
        return;
      }
    }
  }

  Widget _badge(String label, Color color) => DecoratedBox(
    decoration: BoxDecoration(
      color: color,
      borderRadius: BorderRadius.circular(7),
    ),
    child: Padding(
      padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 3),
      child: Text(
        label,
        textScaler: TextScaler.noScaling,
        style: const TextStyle(
          color: Colors.white,
          fontSize: 10.5,
          fontWeight: FontWeight.w700,
        ),
      ),
    ),
  );

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: Text(
          widget.authorName.isEmpty ? '作者作品' : widget.authorName,
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
        ),
        centerTitle: true,
      ),
      body: ValueListenableBuilder<BrowseLayoutSettings>(
        valueListenable: browseLayoutSettings,
        builder: (context, layout, _) {
          final orientation = MediaQuery.orientationOf(context);
          final landscape = orientation == Orientation.landscape;
          final columns = browseGridColumns(
            width: MediaQuery.sizeOf(context).width,
            orientation: orientation,
            portraitColumns: layout.portraitColumns,
            landscapeColumns: layout.landscapeColumns,
          );
          final visible = _visible;
          return CustomScrollView(
            controller: scroll,
            physics: const AlwaysScrollableScrollPhysics(),
            keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
            slivers: [
              SliverToBoxAdapter(
                child: Padding(
                  padding: const EdgeInsets.fromLTRB(16, 8, 16, 4),
                  child: TextField(
                    controller: search,
                    textInputAction: TextInputAction.search,
                    onChanged: (_) => _filter(),
                    onSubmitted: (_) => _filter(),
                    decoration: InputDecoration(
                      isDense: true,
                      hintText: '在作者作品中搜索',
                      prefixIcon: const Icon(Icons.search_rounded, size: 20),
                      suffixIcon: ValueListenableBuilder(
                        valueListenable: search,
                        builder: (context, value, _) => value.text.isEmpty
                            ? const SizedBox.shrink()
                            : IconButton(
                                tooltip: '清除搜索',
                                icon: const Icon(Icons.close_rounded, size: 18),
                                onPressed: () {
                                  search.clear();
                                  _filter();
                                },
                              ),
                      ),
                    ),
                  ),
                ),
              ),
              if (visible.isNotEmpty)
                SliverPadding(
                  padding: EdgeInsets.fromLTRB(16, landscape ? 3 : 6, 16, 0),
                  sliver: SliverGrid.builder(
                    gridDelegate: WorkshopGrid(
                      visible.length,
                      columns,
                      landscape,
                      null,
                    ),
                    itemCount: visible.length,
                    itemBuilder: (context, index) {
                      final item = visible[index];
                      final isSubscribed = subscribed[item.id] == true;
                      final isDownloaded = downloaded.contains(item.id);
                      return Stack(
                        fit: StackFit.expand,
                        children: [
                          WallpaperTile(
                            item,
                            key: ValueKey(item.id),
                            compact: !landscape && columns >= 4,
                            onTap: () => widget.openItem(item),
                          ),
                          if (isSubscribed || isDownloaded)
                            Positioned(
                              top: 6,
                              left: 6,
                              child: IgnorePointer(
                                child: Row(
                                  mainAxisSize: MainAxisSize.min,
                                  children: [
                                    if (isSubscribed)
                                      _badge('已订阅', const Color(0xcc1565c0)),
                                    if (isSubscribed && isDownloaded)
                                      const SizedBox(width: 4),
                                    if (isDownloaded)
                                      _badge('已下载', const Color(0xcc2e7d32)),
                                  ],
                                ),
                              ),
                            ),
                        ],
                      );
                    },
                  ),
                ),
              _footer(visible),
            ],
          );
        },
      ),
    );
  }

  Widget _footer(List<WorkshopItem> visible) {
    if (error != null && items.isEmpty) {
      return SliverFillRemaining(
        hasScrollBody: false,
        child: StatusView(Icons.cloud_off_rounded, '作者作品加载失败', '重试', _refresh),
      );
    }
    if (visible.isEmpty && !loading) {
      return SliverFillRemaining(
        hasScrollBody: false,
        child: query.isEmpty
            ? StatusView(Icons.person_off_outlined, '暂无可显示的作品', '刷新', _refresh)
            : StatusView(Icons.search_off_rounded, '没有匹配的作品', '清除搜索', () {
                search.clear();
                _filter();
              }),
      );
    }
    return SliverToBoxAdapter(
      child: Padding(
        padding: const EdgeInsets.fromLTRB(16, 18, 16, 28),
        child: Center(
          child: error != null
              ? Column(
                  children: [
                    Text(error!),
                    TextButton(onPressed: loadMore, child: const Text('重试')),
                  ],
                )
              : loading
              ? const SizedBox(
                  width: 22,
                  height: 22,
                  child: CircularProgressIndicator(strokeWidth: 2.4),
                )
              : page <= pages
              ? const SizedBox.shrink()
              : Text(
                  '已显示全部 ${items.length} 个作品',
                  style: TextStyle(
                    fontSize: 12.5,
                    color: Theme.of(context).colorScheme.onSurfaceVariant,
                  ),
                ),
        ),
      ),
    );
  }
}
