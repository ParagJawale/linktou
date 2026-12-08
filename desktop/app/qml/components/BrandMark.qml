// SPDX-License-Identifier: GPL-3.0-or-later
import QtQuick
import QtQuick.Shapes
import app.nectarlink

// The Linktou brand mark, shape B: two ink dots at the bottom, joined by a
// bold burnt-orange rainbow arc above them, the arc ends meeting the dots.
// Same geometry as assets/brand/linktou-icon.svg (76x76 grid: arc
// M15 52 A23 30 0 0 1 61 52, stroke 8.5; dots (15,52) and (61,52), r 7).
// A single stroke path (Icons.mark) cannot draw this, the arc is a stroke
// and the dots are fills, so the mark is its own component. The arc and dot
// colors are overridable: on an orange tile the arc is the tile's content
// color and the dots stay ink.
Item {
    id: mark
    property color arcColor: "#E65C00"
    property color dotColor: "#1F1E1B"

    implicitWidth: 24
    implicitHeight: 24

    // Grid coordinates, scaled to this item's size (assumed square).
    readonly property real u: width / 76
    readonly property real arcX0: 15 * u
    readonly property real arcY: 52 * u
    readonly property real arcX1: 61 * u
    readonly property real arcRx: 23 * u
    readonly property real arcRy: 30 * u
    readonly property real dotR: 7 * u

    Shape {
        anchors.fill: parent
        preferredRendererType: Shape.CurveRenderer
        ShapePath {
            strokeColor: mark.arcColor
            strokeWidth: 8.5 * mark.u
            fillColor: "transparent"
            capStyle: ShapePath.RoundCap
            joinStyle: ShapePath.RoundJoin
            PathMove { x: mark.arcX0; y: mark.arcY }
            PathArc {
                x: mark.arcX1
                y: mark.arcY
                radiusX: mark.arcRx
                radiusY: mark.arcRy
                useLargeArc: false
                direction: PathArc.Clockwise
            }
        }
    }
    Rectangle {
        x: mark.arcX0 - mark.dotR
        y: mark.arcY - mark.dotR
        width: mark.dotR * 2
        height: mark.dotR * 2
        radius: mark.dotR
        color: mark.dotColor
    }
    Rectangle {
        x: mark.arcX1 - mark.dotR
        y: mark.arcY - mark.dotR
        width: mark.dotR * 2
        height: mark.dotR * 2
        radius: mark.dotR
        color: mark.dotColor
    }
}
