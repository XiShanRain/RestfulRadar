package com.xishanrain.restful.navigation.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.xishanrain.restful.common.ToolkitIcons
import com.xishanrain.restful.common.UrlPatternUtils
import com.xishanrain.restful.navigation.action.GotoRequestMappingAction
import com.xishanrain.restful.navigation.action.RestServiceItem
import com.xishanrain.restful.navigation.action.RestfulRadarActions
import com.xishanrain.restful.scan.RestScanService
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.IdentityHashMap
import java.util.concurrent.ForkJoinPool
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.JTree
import javax.swing.KeyStroke
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * 右侧工具窗口（对齐原版 RestServices 窗口）：
 * - 工具栏：刷新（重扫）+ 搜索（打开全项目搜索，UI 跟随设置）+ URL 过滤框；
 * - 树：根"共找到 N 个服务" → 模块 → 服务（图标区分方法，文本为 URL）；仅保留搜索过滤，
 *   其余交互与原版一致：单击服务填充下方请求面板、双击/回车跳转源码；
 * - 搜索快捷操作：输入过滤词即展开前 10 个模块；按回车后选中首条结果并把焦点交给树，
 *   唯一结果时同时打开对应源码（焦点仍留在结果节点）。↑/↓ 在结果间移动，Ctrl+1~9/0 按树中序号跳转源码；
 * - 服务节点右键：复制完整 URL / 跳转到源码；
 * - 底部：请求调试面板（method + URL + Send + RequestParams/RequestBody/Response 页签）。
 *
 * 数据统一来自 [RestScanService]（与搜索对话框共用同一份项目级缓存），窗口每次显示自动刷新。
 *
 * 注意：工具窗口的工厂类 [RestServicesToolWindowFactory] 必须保持为 Java 实现。
 * Kotlin 类实现 ToolWindowFactory 时，编译器会为接口所有 default 方法生成转发桥接方法，
 * 其中 getAnchor/getIcon/manage 在部分 IDE 版本中是 @ApiStatus.Internal，会被 Plugin Verifier
 * 判为“使用内部 API”。因此这里只保留面板本身，工厂与面板创建分别放在 Java / Kotlin 中。
 */
class RestServicesPanel(private val project: Project) : JBPanel<JBPanel<*>>(BorderLayout()) {

    private val filterField = JBTextField()
    private val treeRoot = DefaultMutableTreeNode()
    private val treeModel = DefaultTreeModel(treeRoot)
    private val tree = Tree(treeModel)
    private val detailPanel = RestServiceDetailPanel(project)

    private var allItems: List<RestServiceItem> = emptyList()

    /** 后台重载代次：旧任务返回时若代次已变则丢弃结果，避免乱序覆盖新结果。 */
    private var reloadToken = 0

    /** 有搜索词时按树的展示顺序（模块名 → 模块内 URL）记录全部结果，供 ↑/↓ 逐条移动。 */
    private var quickNavItems: List<RestServiceItem> = emptyList()

    /** 前 10 条结果：索引 0..9 分别显示为 1..9、0，供 Ctrl+数字直接跳转。 */
    private var indexedItems: List<RestServiceItem> = emptyList()
    private val shortcutIndexByItem = IdentityHashMap<RestServiceItem, Int>()
    private val itemNodeMap = IdentityHashMap<RestServiceItem, DefaultMutableTreeNode>()

    init {
        add(createNorthPanel(), BorderLayout.NORTH)
        add(createSplitter(), BorderLayout.CENTER)

        // 窗口每次显示时刷新一次（collectItems 未失效时直接返回缓存）
        addComponentListener(object : ComponentAdapter() {
            override fun componentShown(e: ComponentEvent) = reload()
        })

        reload()
    }

    /** 聚焦 URL 过滤框并全选，便于直接输入替换旧关键字（由主入口 Ctrl+Alt+/ 调用）。 */
    fun focusFilterField() {
        IdeFocusManager.getInstance(project).requestFocus(filterField, true)
        filterField.selectAll()
    }

    private fun createNorthPanel(): JComponent {
        val actionGroup = DefaultActionGroup()
        actionGroup.add(object : AnAction("刷新", "重新扫描 REST 服务", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = refresh()
        })
        actionGroup.addSeparator()
        actionGroup.add(object : AnAction("搜索", "在模态对话框中全项目搜索 REST 服务", AllIcons.Actions.Search) {
            override fun actionPerformed(e: AnActionEvent) = openSearch()
        })
        val toolbar = ActionManager.getInstance()
            .createActionToolbar(ActionPlaces.TOOLWINDOW_CONTENT, actionGroup, true)
        toolbar.setTargetComponent(this)

        filterField.toolTipText = "按 URL 过滤：支持 /user/{id} 模板与后缀匹配；留空显示全部。" +
            "输入后回车定位到结果，↑/↓ 切换结果，Ctrl+1~9/0 跳转源码"
        filterField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = applyFilter()
            override fun removeUpdate(e: DocumentEvent?) = applyFilter()
            override fun changedUpdate(e: DocumentEvent?) = applyFilter()
        })
        filterField.registerKeyboardAction({ refresh() },
            KeyStroke.getKeyStroke(KeyEvent.VK_F5, 0), JComponent.WHEN_FOCUSED)
        // 输入完按回车才把焦点交给结果树；逐字符输入期间不抢焦点
        filterField.registerKeyboardAction({ applyQuickNav() },
            KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), JComponent.WHEN_FOCUSED)
        // 焦点回到过滤框后也能直接沿结果上下移动
        filterField.registerKeyboardAction({ moveQuickNavSelection(-1) },
            KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0), JComponent.WHEN_FOCUSED)
        filterField.registerKeyboardAction({ moveQuickNavSelection(1) },
            KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0), JComponent.WHEN_FOCUSED)
        val filterWrapper = JBPanel<JBPanel<*>>(BorderLayout())
        filterWrapper.border = JBUI.Borders.empty(2, 6, 2, 2)
        filterWrapper.add(filterField, BorderLayout.CENTER)

        val northPanel = JBPanel<JBPanel<*>>(BorderLayout())
        northPanel.add(toolbar.getComponent(), BorderLayout.WEST)
        northPanel.add(filterWrapper, BorderLayout.CENTER)
        return northPanel
    }

    private fun createSplitter(): JComponent {
        tree.isRootVisible = true
        tree.showsRootHandles = true
        tree.rowHeight = 20
        tree.cellRenderer = RestNodeRenderer()
        tree.addTreeSelectionListener { handleSelection() }
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && !e.isPopupTrigger) navigateSelected()
            }

            override fun mousePressed(e: MouseEvent) {
                handlePopup(e)
            }

            override fun mouseReleased(e: MouseEvent) {
                handlePopup(e)
            }

            private fun handlePopup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val path = tree.getPathForLocation(e.x, e.y) ?: return
                tree.selectionPath = path
                if (selectedItem() != null) contextMenu().show(tree, e.x, e.y)
            }
        })
        tree.registerKeyboardAction({ navigateSelected() },
            KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), JComponent.WHEN_FOCUSED)
        tree.registerKeyboardAction({ refresh() },
            KeyStroke.getKeyStroke(KeyEvent.VK_F5, 0), JComponent.WHEN_FOCUSED)

        // ↑/↓ 在搜索结果之间移动：只写入 WHEN_FOCUSED 层，清空过滤时移除即可恢复 JTree 默认行为。
        tree.getInputMap(JComponent.WHEN_FOCUSED).apply {
            put(UP_STROKE, QUICK_NAV_UP)
            put(DOWN_STROKE, QUICK_NAV_DOWN)
        }
        tree.actionMap.put(QUICK_NAV_UP, object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) = moveQuickNavSelection(-1)
        })
        tree.actionMap.put(QUICK_NAV_DOWN, object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) = moveQuickNavSelection(1)
        })

        // Ctrl+1~9/0：按树中显示的序号跳转到对应源码；过滤框有焦点时同样可用。
        QUICK_NAV_STROKES.forEachIndexed { index, stroke ->
            tree.registerKeyboardAction({ navigateByIndex(index) }, stroke, JComponent.WHEN_FOCUSED)
            filterField.registerKeyboardAction({ navigateByIndex(index) }, stroke, JComponent.WHEN_FOCUSED)
        }

        val splitter = JBSplitter(true, 0.5f)
        splitter.firstComponent = JBScrollPane(tree)
        splitter.secondComponent = detailPanel
        return splitter
    }

    /** 服务节点右键菜单（对齐原版 Toolkit.NavigatorServiceMenu：复制完整 URL / 跳转到源码）。 */
    private fun contextMenu(): JPopupMenu {
        val menu = JPopupMenu()
        menu.add(JMenuItem("复制完整 URL").apply { addActionListener { copyFullUrl() } })
        menu.add(JMenuItem("跳转到源码").apply { addActionListener { navigateSelected() } })
        return menu
    }

    /**
     * 打开全项目搜索对话框。本面板自己已有 URL 过滤框，因此这里固定弹对话框（不再“打开自己”）。
     */
    private fun openSearch() {
        val action = ActionManager.getInstance().getAction(RestfulRadarActions.GOTO_SERVICE) as? GotoRequestMappingAction
            ?: return
        action.showAsDialog(project)
    }

    /** 刷新：清缓存后重扫（配置文件缓存一并失效）。 */
    private fun refresh() {
        RestScanService.getInstance(project).clearCaches()
        RestHostResolver.invalidate()
        reload()
    }

    private fun reload() {
        if (project.isDisposed) return
        val token = ++reloadToken
        val service = RestScanService.getInstance(project)
        ReadAction.nonBlocking<List<RestServiceItem>> { service.collectItems(false, null) }
            // 扫描依赖 Java 索引：dumb mode 下等待索引就绪再执行，否则会抛 IndexNotReadyException。
            .inSmartMode(project)
            .expireWhen { project.isDisposed }
            // 本面板是工具窗口组件：回调只更新自身 Swing 组件，用 ANY 避免被模态队列挂起。
            .finishOnUiThread(ModalityState.any()) { list ->
                if (token != reloadToken) return@finishOnUiThread
                allItems = list
                applyFilter()
            }
            .submit(ForkJoinPool.commonPool())
    }

    private fun applyFilter() {
        val query = filterField.text
        val normalized = UrlPatternUtils.normalizeUserInput(query)
        val isEmptyQuery = StringUtil.isEmptyOrSpaces(query) || normalized == "/" || normalized.isEmpty()
        val filtered = if (isEmptyQuery) allItems else allItems.filter { UrlPatternUtils.matches(it.url, normalized) }
        rebuildTree(filtered, !isEmptyQuery)
    }

    /**
     * 树结构（对齐原版）：根（服务总数）→ 模块 → 服务（URL）。
     * 有搜索词时额外建立快捷导航索引：前 10 条 URL 编号 1..9、0，并展开前 [AUTO_EXPAND_MODULE_LIMIT] 个模块。
     */
    private fun rebuildTree(items: List<RestServiceItem>, enableQuickNav: Boolean) {
        val root = DefaultMutableTreeNode(RootNode(items.size))
        val grouped = items.groupBy { it.moduleName ?: "未归属模块" }.toSortedMap()
        grouped.forEach { (moduleName, moduleItems) ->
            val moduleNode = DefaultMutableTreeNode(ModuleNode(moduleName))
            moduleItems.sortedBy { it.url }.forEach { moduleNode.add(DefaultMutableTreeNode(it)) }
            root.add(moduleNode)
        }
        treeModel.setRoot(root)
        tree.expandRow(0)

        quickNavItems = emptyList()
        indexedItems = emptyList()
        shortcutIndexByItem.clear()
        itemNodeMap.clear()
        setQuickNavKeysEnabled(enableQuickNav)
        if (!enableQuickNav) {
            tree.repaint()
            return
        }

        // 与树的展示顺序保持一致：模块名排序 → 模块内 URL 排序。
        val ordered = grouped.values.flatMap { group -> group.sortedBy { item -> item.url } }
        quickNavItems = ordered
        indexedItems = ordered.take(QUICK_NAV_LIMIT)
        indexedItems.forEachIndexed { index, item -> shortcutIndexByItem[item] = index }

        fun collectNodes(node: DefaultMutableTreeNode) {
            for (i in 0 until node.childCount) {
                val child = node.getChildAt(i) as DefaultMutableTreeNode
                when (val userObject = child.userObject) {
                    is RestServiceItem -> itemNodeMap[userObject] = child
                    else -> collectNodes(child)
                }
            }
        }
        collectNodes(root)

        // 展开前面的模块，让带序号的 URL 尽量直接可见；达到 10 条可见 URL 即可提前停止。
        var visibleLeaves = 0
        for (i in 0 until root.childCount) {
            val moduleNode = root.getChildAt(i) as DefaultMutableTreeNode
            tree.expandPath(TreePath(moduleNode.path))
            visibleLeaves += moduleNode.childCount
            if (i + 1 >= AUTO_EXPAND_MODULE_LIMIT || visibleLeaves >= QUICK_NAV_LIMIT) break
        }
        tree.repaint()
    }

    /** 仅在有搜索结果时接管树的 ↑/↓；移除的只是本类写入的绑定，JTree 默认行为不受影响。 */
    private fun setQuickNavKeysEnabled(enabled: Boolean) {
        val inputMap = tree.getInputMap(JComponent.WHEN_FOCUSED)
        if (enabled) {
            inputMap.put(UP_STROKE, QUICK_NAV_UP)
            inputMap.put(DOWN_STROKE, QUICK_NAV_DOWN)
        } else {
            inputMap.remove(UP_STROKE)
            inputMap.remove(DOWN_STROKE)
        }
    }

    /**
     * 过滤框按回车时执行：选中第一条结果并把键盘焦点交给树节点。
     * 唯一结果时额外打开源码；用 navigate(false) 避免 IntelliJ 把焦点抢到编辑器，
     * 这样 ↑/↓ 与 Ctrl+数字 仍可直接作用于结果树。
     */
    private fun applyQuickNav() {
        val first = quickNavItems.firstOrNull() ?: return
        selectItem(first)
        if (quickNavItems.size == 1) {
            if (!first.canNavigate()) reload()
            else first.navigate(false)
        }
        IdeFocusManager.getInstance(project).requestFocus(tree, true)
    }

    /** 在结果列表内移动焦点，跳过根节点与模块节点；到头后循环。 */
    private fun moveQuickNavSelection(delta: Int) {
        if (quickNavItems.isEmpty()) {
            // 清空过滤后交还给 JTree 默认行为，避免上下键失效
            val actionName = if (delta < 0) "selectPreviousRow" else "selectNextRow"
            tree.actionMap.get(actionName)?.actionPerformed(
                ActionEvent(tree, ActionEvent.ACTION_PERFORMED, actionName)
            )
            return
        }
        val current = selectedItem()
        val currentIndex = quickNavItems.indexOfFirst { it === current }
        val target = if (currentIndex < 0) {
            if (delta > 0) quickNavItems.first() else quickNavItems.last()
        } else {
            quickNavItems[(currentIndex + delta + quickNavItems.size) % quickNavItems.size]
        }
        selectItem(target)
    }

    /** Ctrl+数字：按树中显示的序号跳转到对应源码。 */
    private fun navigateByIndex(index: Int) {
        val item = indexedItems.getOrNull(index) ?: return
        selectItem(item)
        if (!item.canNavigate()) {
            reload()
            return
        }
        item.navigate(true)
    }

    /** 选中结果节点、确保父节点展开并滚动到可见区域。 */
    private fun selectItem(item: RestServiceItem) {
        val node = itemNodeMap[item] ?: return
        val path = TreePath(node.path)
        tree.expandPath(path.parentPath)
        tree.selectionPath = path
        tree.scrollPathToVisible(path)
    }

    private fun handleSelection() {
        val node = tree.selectionPath?.lastPathComponent as? DefaultMutableTreeNode ?: return
        when (val userObject = node.userObject) {
            is RestServiceItem -> fillDetail(userObject)
            is RootNode, is ModuleNode -> resetDetail()
            else -> Unit
        }
    }

    /** 单击服务节点：填充详情（对齐原版 showServiceDetail）。 */
    private fun fillDetail(item: RestServiceItem) {
        val fallbackUrl = RestHostResolver.DEFAULT_URI + item.url
        val values = runCatching {
            runReadAction {
                val fullUrl = RestHostResolver.serviceHostPrefix(item.module) + item.url
                val method = RestMethodRequestInfo.toPsiMethod(item.psiElement)
                val params = method?.let { RestMethodRequestInfo.buildParamString(it) }.orEmpty()
                val body = method?.let { RestMethodRequestInfo.buildRequestBodyJson(it) }.orEmpty()
                DetailValues(fullUrl, params, body)
            }
        }.getOrElse { DetailValues(fallbackUrl, "", "") }

        detailPanel.resetRequestTabbedPane()
        detailPanel.setMethodValue(item.method?.name ?: "GET")
        detailPanel.setUrlValue(values.fullUrl)
        detailPanel.addRequestParamsTab(values.params)
        if (values.body.isNotBlank()) detailPanel.addRequestBodyTabPanel(values.body)
    }

    /** 根/模块节点：重置详情（对齐原版 resetRestServiceDetail）。 */
    private fun resetDetail() {
        detailPanel.resetRequestTabbedPane()
        detailPanel.setMethodValue("GET")
        detailPanel.setUrlValue("URL")
        detailPanel.initTab()
    }

    private fun selectedItem(): RestServiceItem? =
        (tree.selectionPath?.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? RestServiceItem

    /** 双击/回车：跳转到源码；条目失效时先刷新树。 */
    private fun navigateSelected() {
        val item = selectedItem() ?: return
        if (!item.canNavigate()) {
            reload()
            return
        }
        item.navigate(true)
    }

    private fun copyFullUrl() {
        val item = selectedItem() ?: return
        val fullUrl = RestHostResolver.serviceHostPrefix(item.module) + item.url
        CopyPasteManager.getInstance().setContents(StringSelection(fullUrl))
    }

    private data class DetailValues(val fullUrl: String, val params: String, val body: String)

    private class RootNode(val count: Int)
    private class ModuleNode(val name: String)

    /** 树渲染：根（图标 + 服务总数）/ 模块 / 服务（序号 + 方法图标 + URL）。 */
    private inner class RestNodeRenderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(
            tree: JTree, value: Any?, selected: Boolean, expanded: Boolean,
            leaf: Boolean, row: Int, hasFocus: Boolean
        ) {
            when (val node = (value as? DefaultMutableTreeNode)?.userObject) {
                is RootNode -> {
                    icon = AllIcons.Nodes.Module
                    append("共找到 ${node.count} 个服务", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                }
                is ModuleNode -> {
                    icon = AllIcons.Nodes.Module
                    append(node.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                }
                is RestServiceItem -> {
                    icon = ToolkitIcons.Method.get(node.method)
                    // 前 10 条显示 1..9、0，与 Ctrl+数字 一一对应
                    shortcutIndexByItem[node]?.let { index ->
                        append("${if (index == QUICK_NAV_LIMIT - 1) 0 else index + 1} ", SimpleTextAttributes.LINK_ATTRIBUTES)
                    }
                    append(node.url, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                }
                else -> Unit
            }
        }

        override fun getPreferredSize(): Dimension {
            val size = super.getPreferredSize()
            // 限制单行最大宽度，避免超长 URL 把树撑出过宽的横向滚动条
            size.width = size.width.coerceAtMost(900)
            return size
        }
    }

    companion object {
        /** 须与 plugin.xml 中 `<toolWindow id="...">` 保持一致。 */
        const val TOOL_WINDOW_ID = "RestfulRadar"

        private const val QUICK_NAV_LIMIT = 10
        private const val AUTO_EXPAND_MODULE_LIMIT = 10
        private const val QUICK_NAV_UP = "RestfulRadar.QuickNavUp"
        private const val QUICK_NAV_DOWN = "RestfulRadar.QuickNavDown"
        private val UP_STROKE: KeyStroke = KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0)
        private val DOWN_STROKE: KeyStroke = KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0)
        /** 顺序即索引：0..8 → 显示 1..9，索引 9 → 显示 0。 */
        private val QUICK_NAV_STROKES: List<KeyStroke> = listOf(
            KeyStroke.getKeyStroke(KeyEvent.VK_1, InputEvent.CTRL_DOWN_MASK),
            KeyStroke.getKeyStroke(KeyEvent.VK_2, InputEvent.CTRL_DOWN_MASK),
            KeyStroke.getKeyStroke(KeyEvent.VK_3, InputEvent.CTRL_DOWN_MASK),
            KeyStroke.getKeyStroke(KeyEvent.VK_4, InputEvent.CTRL_DOWN_MASK),
            KeyStroke.getKeyStroke(KeyEvent.VK_5, InputEvent.CTRL_DOWN_MASK),
            KeyStroke.getKeyStroke(KeyEvent.VK_6, InputEvent.CTRL_DOWN_MASK),
            KeyStroke.getKeyStroke(KeyEvent.VK_7, InputEvent.CTRL_DOWN_MASK),
            KeyStroke.getKeyStroke(KeyEvent.VK_8, InputEvent.CTRL_DOWN_MASK),
            KeyStroke.getKeyStroke(KeyEvent.VK_9, InputEvent.CTRL_DOWN_MASK),
            KeyStroke.getKeyStroke(KeyEvent.VK_0, InputEvent.CTRL_DOWN_MASK)
        )

        private val REST_PANEL_KEY: Key<RestServicesPanel> = Key.create("RestfulRadar.RestServicesPanel")

        /** 由 Java 工厂类调用：创建面板并挂到工具窗口内容区。 */
        @JvmStatic
        fun attachTo(project: Project, toolWindow: ToolWindow) {
            val panel = RestServicesPanel(project)
            project.putUserData(REST_PANEL_KEY, panel)
            val content = ContentFactory.getInstance().createContent(panel, null, false)
            content.isCloseable = false
            toolWindow.contentManager.addContent(content)
        }

        /**
         * 弹出/展开右侧 RestfulRadar 工具窗口，并把焦点放到 URL 过滤框。
         * 供主入口 Ctrl+Alt+/ 的“面板形态”使用。窗口不存在时返回 false。
         */
        @JvmStatic
        fun activateAndFocusFilter(project: Project): Boolean {
            val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return false
            toolWindow.activate(null, true)
            // 内容可能刚被懒加载创建，延后一拍再抢焦点（对话框/编辑器焦点切换也在此时进行）。
            ApplicationManager.getApplication().invokeLater({
                project.getUserData(REST_PANEL_KEY)?.focusFilterField()
            }, ModalityState.nonModal())
            return true
        }
    }
}
