// SPDX-License-Identifier: GPL-3.0-or-later
import QtQuick
import app.nectarlink

// Coco: the thin tab for the coco-mcp server (coco-mcp plan, Phase 2).
// Four sections, nothing more: chat is a button that opens muse.ai, the
// workflows run from here, approvals are answered here, and status shows
// what the server sees. Display + approvals + run buttons only; anything
// needing new engine work goes in the server, not this tab.
Item {
    id: page
    property bool active: false
    readonly property bool windowShown: Window.window !== null
        && Window.window.visible
        && Window.window.visibility !== Window.Hidden
        && Window.window.visibility !== Window.Minimized
    readonly property bool liveActive: active && windowShown

    readonly property var workflows: {
        try { const p = JSON.parse(Coco.workflows); return Array.isArray(p) ? p : [] } catch (e) { return [] }
    }
    readonly property var approvals: {
        try { const p = JSON.parse(Coco.approvals); return Array.isArray(p) ? p : [] } catch (e) { return [] }
    }
    readonly property var status: {
        try { const p = JSON.parse(Coco.status); return p && typeof p === "object" ? p : {} } catch (e) { return {} }
    }
    readonly property var lastRun: {
        try { const p = JSON.parse(Coco.lastRun); return p && typeof p === "object" ? p : null } catch (e) { return null }
    }
    readonly property bool serverDown: Coco.serverState === "down" || Coco.serverState === "mismatch"
    readonly property string stateLabel: {
        switch (Coco.serverState) {
        case "running": return qsTr("Running")
        case "down": return qsTr("Not running")
        case "mismatch": return qsTr("Wrong version")
        default: return qsTr("Starting…")
        }
    }

    // Polls the server every 2 seconds while the tab is open (plan §4.2):
    // pending approvals, workflows, health and status. Also what starts
    // the server lazily on first refresh.
    Timer {
        interval: 2000
        running: page.liveActive
        repeat: true
        triggeredOnStart: true
        onTriggered: Coco.refresh()
    }
    Component.onCompleted: if (liveActive) Coco.refresh()

    Flickable {
        anchors.fill: parent
        anchors.leftMargin: Theme.contentPadding
        anchors.rightMargin: Theme.contentPadding
        contentWidth: width
        contentHeight: sections.height
        boundsBehavior: Flickable.StopAtBounds
        clip: true

        Column {
            id: sections
            width: parent.width
            spacing: 16
            topPadding: 16
            bottomPadding: 24

            Txt {
                role: "title"
                text: qsTr("Coco")
            }
            Txt {
                role: "body"
                muted: true
                wrapMode: Text.WordWrap
                width: parent.width
                text: qsTr("Coco's tools, run from here. The server does the work; this tab shows it and answers its approvals.")
            }

            // ---- The server is down: say so plainly, with a Restart button ----
            Card {
                width: parent.width
                visible: page.serverDown
                Column {
                    width: parent.width
                    spacing: 8
                    Txt {
                        role: "label"
                        text: qsTr("Coco server not running")
                    }
                    Txt {
                        role: "body"
                        wrapMode: Text.WordWrap
                        width: parent.width
                        text: Coco.lastError.length > 0 ? Coco.lastError
                            : qsTr("The coco-mcp server is not answering. Workflows and approvals wait until it is back.")
                    }
                    Button {
                        text: qsTr("Restart server")
                        enabled: !Coco.busy
                        onClicked: Coco.restartServer()
                    }
                }
            }

            // ---- Chat ----
            Card {
                width: parent.width
                Column {
                    width: parent.width
                    spacing: 8
                    Txt { role: "label"; text: qsTr("Chat") }
                    Txt {
                        role: "body"
                        wrapMode: Text.WordWrap
                        width: parent.width
                        text: qsTr("Chat lives in Muse, not here. This button opens it in your browser.")
                    }
                    Button {
                        text: qsTr("Open Muse chat")
                        onClicked: Coco.openChat()
                    }
                }
            }

            // ---- Workflows ----
            Card {
                width: parent.width
                Column {
                    width: parent.width
                    spacing: 12
                    Txt { role: "label"; text: qsTr("Workflows") }
                    Txt {
                        role: "body"
                        muted: true
                        wrapMode: Text.WordWrap
                        width: parent.width
                        visible: page.workflows.length === 0 && !page.serverDown
                        text: qsTr("No workflows listed yet.")
                    }
                    Repeater {
                        model: page.workflows
                        delegate: Column {
                            required property var modelData
                            width: parent.width
                            spacing: 4
                            Txt {
                                role: "body"
                                width: parent.width
                                wrapMode: Text.WordWrap
                                text: modelData.name || modelData.id
                            }
                            Txt {
                                role: "caption"
                                muted: true
                                width: parent.width
                                wrapMode: Text.WordWrap
                                text: (modelData.description || "")
                                    + (modelData.steps !== undefined ? qsTr(" · %n step(s)", "", modelData.steps) : "")
                                    + (modelData.maxTier >= 2 ? qsTr(" · needs approval") : "")
                            }
                            Row {
                                spacing: 8
                                Button {
                                    text: qsTr("Run")
                                    size: "sm"
                                    enabled: !Coco.busy && !page.serverDown
                                    onClicked: Coco.runWorkflow(modelData.id, false)
                                }
                                Button {
                                    text: qsTr("Dry run")
                                    variant: "tonal"
                                    size: "sm"
                                    enabled: !Coco.busy && !page.serverDown
                                    onClicked: Coco.runWorkflow(modelData.id, true)
                                }
                            }
                        }
                    }
                    // The last run record, when there is one.
                    Column {
                        width: parent.width
                        spacing: 4
                        visible: page.lastRun !== null
                        Txt {
                            role: "caption"
                            muted: true
                            text: qsTr("Last run")
                        }
                        Txt {
                            role: "body"
                            width: parent.width
                            wrapMode: Text.WordWrap
                            text: {
                                if (!page.lastRun) return ""
                                if (page.lastRun.pending === true)
                                    return qsTr("Waiting for approval: %1").arg(page.lastRun.summary || page.lastRun.tool || "")
                                if (page.lastRun.ok === false)
                                    return qsTr("Failed: %1").arg(page.lastRun.error || "")
                                if (page.lastRun.ok === true)
                                    return qsTr("Finished: %1").arg(page.lastRun.name || page.lastRun.workflowId || "")
                                return JSON.stringify(page.lastRun)
                            }
                        }
                    }
                    Txt {
                        role: "body"
                        color: Theme.error
                        wrapMode: Text.WordWrap
                        width: parent.width
                        visible: Coco.lastError.length > 0
                        text: Coco.lastError
                    }
                }
            }

            // ---- Approvals ----
            Card {
                width: parent.width
                Column {
                    width: parent.width
                    spacing: 12
                    Txt {
                        role: "label"
                        text: page.approvals.length > 0
                            ? qsTr("Approvals waiting (%n)", "", page.approvals.length)
                            : qsTr("Approvals")
                    }
                    Txt {
                        role: "body"
                        muted: true
                        wrapMode: Text.WordWrap
                        width: parent.width
                        visible: page.approvals.length === 0
                        text: qsTr("Nothing waiting. A Tier 2 or Tier 3 step stops here until you answer it; it never runs on its own.")
                    }
                    Repeater {
                        model: page.approvals
                        delegate: Column {
                            required property var modelData
                            width: parent.width
                            spacing: 6
                            Txt {
                                role: "body"
                                width: parent.width
                                wrapMode: Text.WordWrap
                                text: modelData.summary || modelData.tool || ""
                            }
                            Txt {
                                role: "caption"
                                muted: true
                                width: parent.width
                                text: qsTr("Tier %1 · %2 · waiting %3s").arg(modelData.tier || "?").arg(modelData.tool || "").arg(modelData.waitedSeconds || 0)
                            }
                            // Tier 3 needs a PIN as well: typed here, only
                            // "a PIN was typed" is sent to the server.
                            Rectangle {
                                width: 180
                                height: 36
                                radius: Theme.radiusSm
                                color: Theme.surfaceContainerHigh
                                border.width: pinInput.activeFocus ? 2 : 1
                                border.color: pinInput.activeFocus ? Theme.primary : Theme.outlineVariant
                                visible: (modelData.tier || 0) >= 3
                                Txt {
                                    anchors.fill: parent
                                    anchors.margins: 10
                                    verticalAlignment: Text.AlignVCenter
                                    text: qsTr("PIN")
                                    muted: true
                                    visible: pinInput.text.length === 0
                                }
                                TextInput {
                                    id: pinInput
                                    anchors.fill: parent
                                    anchors.margins: 10
                                    verticalAlignment: Text.AlignVCenter
                                    echoMode: TextInput.Password
                                    maximumLength: 32
                                    selectByMouse: true
                                    clip: true
                                    color: Theme.surfaceContent
                                    font.family: Theme.fontUi
                                    font.pixelSize: Theme.textPx(14)
                                    renderType: Theme.textRenderType
                                    Accessible.name: qsTr("PIN for Tier 3 approval")
                                }
                            }
                            Row {
                                spacing: 8
                                Button {
                                    text: qsTr("Allow")
                                    size: "sm"
                                    enabled: !Coco.busy
                                    onClicked: Coco.resolveApproval(modelData.id, true, (modelData.tier || 0) >= 3 ? pinInput.text : "")
                                }
                                Button {
                                    text: qsTr("Deny")
                                    variant: "tonal"
                                    size: "sm"
                                    enabled: !Coco.busy
                                    onClicked: Coco.resolveApproval(modelData.id, false, "")
                                }
                            }
                        }
                    }
                }
            }

            // ---- Status ----
            Card {
                width: parent.width
                Column {
                    width: parent.width
                    spacing: 8
                    Txt { role: "label"; text: qsTr("Status") }
                    Txt {
                        role: "body"
                        width: parent.width
                        wrapMode: Text.WordWrap
                        text: qsTr("Server: %1 · %2").arg(page.stateLabel).arg(Coco.serverVersion.length > 0 ? Coco.serverVersion : "—")
                    }
                    Txt {
                        role: "body"
                        muted: true
                        width: parent.width
                        wrapMode: Text.WordWrap
                        text: qsTr("Transport: stdio · %1").arg(page.status.serverPath || "")
                    }
                    Txt {
                        role: "body"
                        muted: true
                        width: parent.width
                        wrapMode: Text.WordWrap
                        visible: page.status.httpEnabled === true
                        text: qsTr("HTTP transport is on (Phase 3).")
                    }
                    Txt {
                        role: "body"
                        width: parent.width
                        wrapMode: Text.WordWrap
                        text: {
                            const mcp = page.status.windowsMcp || {}
                            if (mcp.ok === true) return qsTr("Windows-MCP: reachable (%n tool(s))", "", mcp.tools || 0)
                            if (mcp.configured === false) return qsTr("Windows-MCP: not configured (no API key on this PC)")
                            if (mcp.ok === false) return qsTr("Windows-MCP: unreachable (%1)").arg(mcp.reason || "")
                            return qsTr("Windows-MCP: unknown")
                        }
                    }
                    Txt {
                        role: "body"
                        width: parent.width
                        wrapMode: Text.WordWrap
                        text: {
                            const b = page.status.bridge || {}
                            if (b.ok === true || b.healthy === true) return qsTr("Bridge: healthy")
                            if (b.ok === false || b.healthy === false) return qsTr("Bridge: unhealthy")
                            return qsTr("Bridge: unknown")
                        }
                    }
                    Txt {
                        role: "body"
                        width: parent.width
                        wrapMode: Text.WordWrap
                        text: {
                            const t = page.status.trading || {}
                            return t.present === true ? qsTr("Trading status file: present")
                                : t.present === false ? qsTr("Trading status file: missing")
                                : qsTr("Trading status file: unknown")
                        }
                    }
                    Txt {
                        role: "body"
                        width: parent.width
                        wrapMode: Text.WordWrap
                        text: {
                            const brain = page.status.brain || {}
                            const chain = brain.headlessFallbackChain || []
                            if (brain.active) return qsTr("Fallback brain: %1%2").arg(brain.active).arg(chain.length > 0 ? "" : qsTr(" (no fallback keys on this PC; Muse is webview-only and cannot run headless)"))
                            return qsTr("Fallback brain: unknown")
                        }
                    }
                    Txt {
                        role: "body"
                        width: parent.width
                        wrapMode: Text.WordWrap
                        text: {
                            const a = page.status.audit || {}
                            if (a.ok === true) return qsTr("Audit log: chain OK (%n entries)", "", a.entries || 0)
                            if (a.ok === false) return qsTr("Audit log: BROKEN (%1)").arg(a.reason || "")
                            return qsTr("Audit log: unknown")
                        }
                    }
                    // The last audit entries (the verify above re-runs on
                    // every 2-second poll, so there is no separate button).
                    Txt {
                        role: "caption"
                        muted: true
                        visible: Array.isArray(page.status.auditTail) && page.status.auditTail.length > 0
                        text: qsTr("Last audit entries")
                    }
                    Repeater {
                        model: Array.isArray(page.status.auditTail) ? page.status.auditTail : []
                        delegate: Txt {
                            required property var modelData
                            role: "caption"
                            muted: true
                            width: parent.width
                            wrapMode: Text.WordWrap
                            text: String(modelData.at || "").slice(11, 19) + "  " + (modelData.tool || "") + "  " + (modelData.outcome || "")
                        }
                    }
                }
            }
        }
    }
}
