"""Custom Qt widgets, vector icon renderer, GUI state models, and thread signals."""

from __future__ import annotations

from dataclasses import dataclass

from PySide6.QtCore import QObject, QPointF, QRectF, Qt, Signal
from PySide6.QtGui import QColor, QIcon, QPainter, QPainterPath, QPen, QPixmap
from PySide6.QtWidgets import QLabel, QSlider, QStyle, QStyleOptionSlider, QWidget

from ..models import Episode


def make_icon(kind: str, color: str = "#e2e8f0", size: int = 18) -> QIcon:
    """Draw crisp DPI-independent vector icons using QPainter."""
    pm = QPixmap(size, size)
    pm.fill(Qt.transparent)
    p = QPainter(pm)
    p.setRenderHint(QPainter.Antialiasing)
    c = QColor(color)
    pen = QPen(c, max(1.5, size * 0.1), Qt.SolidLine, Qt.RoundCap, Qt.RoundJoin)
    p.setPen(pen)
    s = float(size)

    if kind == "play":
        p.setPen(Qt.NoPen)
        p.setBrush(c)
        path = QPainterPath()
        path.moveTo(s * 0.30, s * 0.20)
        path.lineTo(s * 0.78, s * 0.50)
        path.lineTo(s * 0.30, s * 0.80)
        path.closeSubpath()
        p.drawPath(path)
    elif kind == "pause":
        p.setPen(Qt.NoPen)
        p.setBrush(c)
        p.drawRoundedRect(QRectF(s * 0.24, s * 0.22, s * 0.19, s * 0.56), 1.5, 1.5)
        p.drawRoundedRect(QRectF(s * 0.57, s * 0.22, s * 0.19, s * 0.56), 1.5, 1.5)
    elif kind == "stop":
        p.setPen(Qt.NoPen)
        p.setBrush(c)
        p.drawRoundedRect(QRectF(s * 0.26, s * 0.26, s * 0.48, s * 0.48), 2.0, 2.0)
    elif kind == "next":
        p.setPen(Qt.NoPen)
        p.setBrush(c)
        path = QPainterPath()
        path.moveTo(s * 0.20, s * 0.22)
        path.lineTo(s * 0.62, s * 0.50)
        path.lineTo(s * 0.20, s * 0.78)
        path.closeSubpath()
        p.drawPath(path)
        p.drawRoundedRect(QRectF(s * 0.68, s * 0.23, s * 0.12, s * 0.54), 1.5, 1.5)
    elif kind == "prev":
        p.setPen(Qt.NoPen)
        p.setBrush(c)
        p.drawRoundedRect(QRectF(s * 0.20, s * 0.23, s * 0.12, s * 0.54), 1.5, 1.5)
        path = QPainterPath()
        path.moveTo(s * 0.80, s * 0.22)
        path.lineTo(s * 0.38, s * 0.50)
        path.lineTo(s * 0.80, s * 0.78)
        path.closeSubpath()
        p.drawPath(path)
    elif kind == "globe":
        p.drawEllipse(QRectF(s * 0.16, s * 0.16, s * 0.68, s * 0.68))
        p.drawEllipse(QRectF(s * 0.34, s * 0.16, s * 0.32, s * 0.68))
        p.drawLine(QPointF(s * 0.17, s * 0.50), QPointF(s * 0.83, s * 0.50))
    elif kind == "folder":
        path = QPainterPath()
        path.moveTo(s * 0.15, s * 0.28)
        path.lineTo(s * 0.40, s * 0.28)
        path.lineTo(s * 0.48, s * 0.38)
        path.lineTo(s * 0.85, s * 0.38)
        path.lineTo(s * 0.85, s * 0.76)
        path.lineTo(s * 0.15, s * 0.76)
        path.closeSubpath()
        p.drawPath(path)
    elif kind == "plus":
        p.drawLine(QPointF(s * 0.50, s * 0.22), QPointF(s * 0.50, s * 0.78))
        p.drawLine(QPointF(s * 0.22, s * 0.50), QPointF(s * 0.78, s * 0.50))
    elif kind == "up":
        path = QPainterPath()
        path.moveTo(s * 0.24, s * 0.62)
        path.lineTo(s * 0.50, s * 0.34)
        path.lineTo(s * 0.76, s * 0.62)
        p.drawPath(path)
    elif kind == "down":
        path = QPainterPath()
        path.moveTo(s * 0.24, s * 0.38)
        path.lineTo(s * 0.50, s * 0.66)
        path.lineTo(s * 0.76, s * 0.38)
        p.drawPath(path)
    elif kind == "volume":
        p.setPen(Qt.NoPen)
        p.setBrush(c)
        path = QPainterPath()
        path.moveTo(s * 0.16, s * 0.38)
        path.lineTo(s * 0.34, s * 0.38)
        path.lineTo(s * 0.54, s * 0.22)
        path.lineTo(s * 0.54, s * 0.78)
        path.lineTo(s * 0.34, s * 0.62)
        path.lineTo(s * 0.16, s * 0.62)
        path.closeSubpath()
        p.drawPath(path)
        p.setPen(pen)
        p.setBrush(Qt.NoBrush)
        p.drawArc(QRectF(s * 0.52, s * 0.32, s * 0.24, s * 0.36), -50 * 16, 100 * 16)
        p.drawArc(QRectF(s * 0.56, s * 0.20, s * 0.32, s * 0.60), -55 * 16, 110 * 16)
    elif kind == "mute":
        p.setPen(Qt.NoPen)
        p.setBrush(c)
        path = QPainterPath()
        path.moveTo(s * 0.16, s * 0.38)
        path.lineTo(s * 0.34, s * 0.38)
        path.lineTo(s * 0.54, s * 0.22)
        path.lineTo(s * 0.54, s * 0.78)
        path.lineTo(s * 0.34, s * 0.62)
        path.lineTo(s * 0.16, s * 0.62)
        path.closeSubpath()
        p.drawPath(path)
        p.setPen(pen)
        p.drawLine(QPointF(s * 0.65, s * 0.36), QPointF(s * 0.85, s * 0.64))
        p.drawLine(QPointF(s * 0.85, s * 0.36), QPointF(s * 0.65, s * 0.64))
    elif kind == "refresh":
        p.drawArc(QRectF(s * 0.18, s * 0.18, s * 0.64, s * 0.64), 35 * 16, 290 * 16)
        p.drawLine(QPointF(s * 0.72, s * 0.20), QPointF(s * 0.82, s * 0.34))
        p.drawLine(QPointF(s * 0.82, s * 0.34), QPointF(s * 0.64, s * 0.36))

    p.end()
    return QIcon(pm)


class ClickableSlider(QSlider):
    """QSlider that supports direct click-to-jump as well as smooth dragging."""

    def mousePressEvent(self, event) -> None:
        if event.button() == Qt.LeftButton:
            opt = QStyleOptionSlider()
            self.initStyleOption(opt)
            groove = self.style().subControlRect(QStyle.CC_Slider, opt, QStyle.SC_SliderGroove, self)
            handle = self.style().subControlRect(QStyle.CC_Slider, opt, QStyle.SC_SliderHandle, self)
            if not handle.contains(event.position().toPoint()):
                span = max(1, groove.width() - handle.width())
                pos = event.position().x() - groove.x() - handle.width() / 2.0
                val = QStyle.sliderValueFromPosition(self.minimum(), self.maximum(), int(pos), span)
                self.setValue(val)
        super().mousePressEvent(event)


class ElidedLabel(QLabel):
    """QLabel that smoothly elides long titles when the window shrinks."""

    def __init__(self, text: str = "", parent: QWidget | None = None) -> None:
        super().__init__(text, parent)
        self._full_text = text
        self.setMinimumWidth(40)

    def setText(self, text: str) -> None:  # type: ignore[override]
        self._full_text = text
        self._apply_elide()

    def resizeEvent(self, event) -> None:
        super().resizeEvent(event)
        self._apply_elide()

    def _apply_elide(self) -> None:
        elided = self.fontMetrics().elidedText(self._full_text, Qt.ElideRight, max(20, self.width() - 4))
        super().setText(elided)


@dataclass
class PlaylistTab:
    """GUI representation of an open playlist tab."""

    pl_id: int
    title: str
    file_path: str | None
    episodes: list[Episode]


class AppSignals(QObject):
    """Cross-thread Qt signals for updating UI from background workers."""

    tvs_discovered = Signal(list)
    tv_state = Signal(dict)
    volume_updated = Signal(int, bool)
    subtitle_synced = Signal(bool)
    ssap_status = Signal(str, str)
    progress_updated = Signal(object, int, int, bool)
    kodi_tracks_updated = Signal(object)
    dev_renewed = Signal(bool, str)
    play_error = Signal(str)
    toast_msg = Signal(str)
    log_msg = Signal(str)
    url_probed = Signal(object, bool)
    tree_refresh = Signal()
