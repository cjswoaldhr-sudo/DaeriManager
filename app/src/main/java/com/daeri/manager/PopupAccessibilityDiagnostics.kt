package com.daeri.manager

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

internal object PopupAccessibilityDiagnostics {
    private const val TARGET_PACKAGE = "com.kakao.wheel.driver"
    private const val MAX_NODES = 400
    private const val MAX_TREE_CHARS = 30000
    private val lastSignatures = mutableMapOf<String, String>()

    @Synchronized
    fun capture(service: AccessibilityService, event: AccessibilityEvent, activeRoot: AccessibilityNodeInfo?, source: String): String? {
        val output = StringBuilder()
        val textValues = mutableListOf<String>()
        val descriptionValues = mutableListOf<String>()
        val otherValues = mutableListOf<String>()
        val windows: List<AccessibilityWindowInfo>? = try { service.windows } catch (_: Exception) { null }
        val display = DisplayMetrics()
        try {
            @Suppress("DEPRECATION")
            (service.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager)
                .defaultDisplay.getRealMetrics(display)
        } catch (_: Exception) {}
        var nodeCount = 0
        var truncated = false
        val closeCandidates = linkedSetOf<String>()
        fun clean(value: CharSequence?): String = value?.toString()?.replace("\n", " ")?.replace("\r", " ")?.trim().orEmpty()
        fun dumpNode(node: AccessibilityNodeInfo, depth: Int, tree: StringBuilder) {
            if (nodeCount >= MAX_NODES || output.length + tree.length >= MAX_TREE_CHARS) { truncated = true; return }
            nodeCount++
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val text = clean(node.text)
            val desc = clean(node.contentDescription)
            if (text.isNotBlank()) textValues.add(text)
            if (desc.isNotBlank()) descriptionValues.add(desc)
            val extra = mutableListOf<String>()
            if (Build.VERSION.SDK_INT >= 26) {
                val hint = clean(node.hintText)
                val pane = clean(node.paneTitle)
                val tooltip = clean(node.tooltipText)
                val state = clean(node.stateDescription)
                if (hint.isNotBlank()) extra.add("hint=" + hint)
                if (pane.isNotBlank()) extra.add("paneTitle=" + pane)
                if (tooltip.isNotBlank()) extra.add("tooltip=" + tooltip)
                if (state.isNotBlank()) extra.add("state=" + state)
                otherValues.addAll(listOf(hint, pane, tooltip, state).filter { it.isNotBlank() })
            }
            val actions = try { node.actionList.joinToString(",") { it.id.toString() + ":" + clean(it.label) } } catch (_: Exception) { "확인실패" }
            val isTopRight = display.widthPixels > 0 &&
                bounds.centerX() >= (display.widthPixels * 0.72f).toInt() &&
                bounds.top >= 0 &&
                bounds.top <= (display.heightPixels * 0.28f).toInt()
            val closeText = listOf(text, desc, clean(node.viewIdResourceName))
                .any { value -> value.contains("닫기") || value == "X" || value == "×" || value.contains("close", ignoreCase = true) }
            if (isTopRight && (node.isClickable || closeText)) {
                closeCandidates.add(
                    "class=" + clean(node.className) +
                    " id=" + node.viewIdResourceName.orEmpty() +
                    " text=[" + text + "] desc=[" + desc + "]" +
                    " bounds=" + bounds +
                    " clickable=" + node.isClickable +
                    " enabled=" + node.isEnabled +
                    " actions=[" + actions + "]"
                )
            }
            tree.append("NODE#" + nodeCount + " depth=" + depth + " pkg=" + clean(node.packageName) +
                " class=" + clean(node.className) + " id=" + node.viewIdResourceName.orEmpty() +
                " text=[" + text + "] desc=[" + desc + "] " + extra.joinToString(" ") +
                " bounds=" + bounds + " size=" + bounds.width() + "x" + bounds.height() +
                " clickable=" + node.isClickable + " longClickable=" + node.isLongClickable +
                " focusable=" + node.isFocusable + " focused=" + node.isFocused +
                " selected=" + node.isSelected + " enabled=" + node.isEnabled +
                " visible=" + node.isVisibleToUser + " scrollable=" + node.isScrollable +
                " important=" + node.isImportantForAccessibility +
                " childCount=" + node.childCount + " actions=[" + actions + "]\n")
            for (i in 0 until node.childCount) {
                if (nodeCount >= MAX_NODES || output.length + tree.length >= MAX_TREE_CHARS) { truncated = true; break }
                val child = node.getChild(i) ?: continue
                dumpNode(child, depth + 1, tree)
            }
        }
        val eventTexts = event.text.map { clean(it) }.filter { it.isNotBlank() }
        val eventDescription = clean(event.contentDescription)
        output.append("수집경로=" + source + "; 수집시각=" + System.currentTimeMillis() +
            "; 이벤트=" + event.eventType + "; eventTime=" + event.eventTime +
            "; eventPackage=" + clean(event.packageName) + "; eventClass=" + clean(event.className) +
            "; windowId=" + event.windowId + "; action=" + event.action +
            "; movementGranularity=" + event.movementGranularity +
            "; contentChangeTypes=" + (if (Build.VERSION.SDK_INT >= 19) event.contentChangeTypes else "N/A") +
            "; eventText=[" + eventTexts.joinToString(" | ").take(1200) + "]; eventDescription=[" + eventDescription + "]\n")
        output.append("DISPLAY widthPixels=" + display.widthPixels + "; heightPixels=" + display.heightPixels +
            "; density=" + display.density + "; densityDpi=" + display.densityDpi +
            "; scaledDensity=" + display.scaledDensity + "\n")
        val eventSource = try { event.source } catch (_: Exception) { null }
        if (eventSource != null) {
            val sourceBounds = Rect()
            try { eventSource.getBoundsInScreen(sourceBounds) } catch (_: Exception) {}
            output.append("EVENT_SOURCE pkg=" + clean(eventSource.packageName) +
                "; class=" + clean(eventSource.className) + "; viewId=" + eventSource.viewIdResourceName.orEmpty() +
                "; text=[" + clean(eventSource.text) + "]; desc=[" + clean(eventSource.contentDescription) +
                "]; bounds=" + sourceBounds + "\n")
            val sourceTree = StringBuilder()
            dumpNode(eventSource, 0, sourceTree)
            output.append("EVENT_SOURCE_TREE {\n").append(sourceTree).append("}\n")
        } else {
            output.append("EVENT_SOURCE 없음\n")
        }
        if (windows == null) {
            output.append("접근성창목록=확인실패\n")
        } else {
            output.append("접근성창개수=" + windows.size + "\n")
            windows.sortedByDescending { it.layer }.forEachIndexed { index, window ->
                val bounds = Rect()
                try { window.getBoundsInScreen(bounds) } catch (_: Exception) {}
                val root = try { window.root } catch (_: Exception) { null }
                val pkg = clean(root?.packageName)
                val title = if (Build.VERSION.SDK_INT >= 24) clean(window.title) else ""
                output.append("WINDOW#" + index + " id=" + window.id + " type=" + window.type +
                    " layer=" + window.layer + " pkg=" + pkg + " title=[" + title + "] bounds=" + bounds +
                    " active=" + window.isActive + " focused=" + window.isFocused + "\n")
                if (root != null) {
                    if (pkg == TARGET_PACKAGE || pkg.isBlank()) {
                        val tree = StringBuilder()
                        dumpNode(root, 0, tree)
                        output.append("WINDOW_TREE#" + index + " {\n").append(tree).append("}\n")
                    } else {
                        // 다른 앱/시스템 창은 목록 메타정보만 남기고 전체 노드 트리는 수집하지 않는다.
                        // 카카오T대리 화면의 팝업 트리가 다른 앱 로그에 묻히는 것을 방지한다.
                        output.append("WINDOW_TREE#" + index + " 생략=대상앱외창(pkg=" + pkg + ")\n")
                    }
                }
            }
        }
        val activeSummary = if (activeRoot == null) "activeRoot=없음" else {
            val bounds = Rect()
            activeRoot.getBoundsInScreen(bounds)
            "activeRoot=있음 pkg=" + clean(activeRoot.packageName) + " class=" + clean(activeRoot.className) +
                " windowId=" + activeRoot.windowId + " bounds=" + bounds
        }
        output.append(activeSummary).append("\n")
        if (activeRoot != null && (windows == null || windows.none { it.id == activeRoot.windowId })) {
            val activePackage = clean(activeRoot.packageName)
            if (activePackage == TARGET_PACKAGE || activePackage.isBlank()) {
                val tree = StringBuilder()
                dumpNode(activeRoot, 0, tree)
                output.append("ACTIVE_ROOT_TREE {\n").append(tree).append("}\n")
            } else {
                output.append("ACTIVE_ROOT_TREE 생략=대상앱외창(pkg=" + activePackage + ")\n")
            }
        }
        output.append("상단우측_X후보수=" + closeCandidates.size + "\n")
        closeCandidates.forEachIndexed { index, candidate ->
            output.append("상단우측_X후보#" + index + " " + candidate + "\n")
        }
        val allText = (eventTexts + textValues).joinToString(" | ")
        val allDescriptions = (listOf(eventDescription) + descriptionValues).filter { it.isNotBlank() }.joinToString(" | ")
        val allOther = otherValues.joinToString(" | ")
        val cluePattern = Regex("""출발지?|도착지?|\d{1,3}(?:,\d{3})+\s*원?|\d{4,}\s*원?|\d+(?:\.\d+)?\s*km|\d+\s*분""", RegexOption.IGNORE_CASE)
        val clueFound = cluePattern.containsMatchIn(allText) || cluePattern.containsMatchIn(allDescriptions) || cluePattern.containsMatchIn(allOther)
        val separateWindow = windows?.any { window ->
            val root = try { window.root } catch (_: Exception) { null }
            root?.packageName?.toString() == TARGET_PACKAGE && activeRoot != null && activeRoot.windowId != window.id
        } == true
        val report = "판정: 팝업단서트리존재=" + (if (clueFound) "O" else "X") +
            "; text속성=" + (if (allText.isNotBlank()) "O" else "X") +
            "; contentDescription속성=" + (if (allDescriptions.isNotBlank()) "O" else "X") +
            "; 기타속성(hint/pane/tooltip/state)=" + (if (allOther.isNotBlank()) "O" else "X") +
            "; 별도접근성창=" + (if (windows == null || activeRoot == null) "확인실패" else if (separateWindow) "O" else "X") +
            "; activeRoot=" + (if (activeRoot != null) "O" else "X") +
            "; 접근성창목록=" + (if (windows != null) "확인됨" else "확인실패") +
            "; 노드수=" + nodeCount + "; 잘림=" + (if (truncated) "O" else "X") + "\n"
        val message = (report + output.toString()).take(MAX_TREE_CHARS)
        // 시각만 다른 동일 트리는 중복 저장하지 않고, 실제 이벤트/노드 내용 변화는 보존한다.
        val signatureSource = message
            .replace(Regex("수집시각=\\d+"), "수집시각=*")
            .replace(Regex("eventTime=\\d+"), "eventTime=*")
        val signature = signatureSource.hashCode().toString()
        if (lastSignatures[source] == signature) return null
        lastSignatures[source] = signature
        if (lastSignatures.size > 20) {
            val firstKey = lastSignatures.keys.firstOrNull()
            if (firstKey != null && firstKey != source) lastSignatures.remove(firstKey)
        }
        return message
    }
}