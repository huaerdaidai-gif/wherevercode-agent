"""Navigation contract for the dual-end eight-screen acceptance walk.

The contract deliberately uses only stable route labels and accessibility
markers. Service names, account counts, repository names and deployment
addresses are user-supplied application data and must not be hard-coded here.
"""

from dataclasses import dataclass, field
from typing import Sequence


@dataclass(frozen=True)
class WalkScreen:
    screen_id: str
    title: str
    # Drawer entry for top-level screens; control-card entry for nested screens.
    entry: str
    # Marker identifiers or labels that must be visible on the captured screen.
    markers: Sequence[str] = field(default_factory=tuple)
    parent: str | None = None


SCREENS: tuple[WalkScreen, ...] = (
    WalkScreen(
        screen_id="home",
        title="首页",
        entry="对话",
        markers=("home.agentSelectorButton", "home.plusMenu", "对话"),
    ),
    WalkScreen(
        screen_id="channel",
        title="频道",
        entry="频道",
        markers=("channels.addButton", "channel.composer.plus", "频道"),
    ),
    WalkScreen(
        screen_id="control",
        title="控制",
        entry="控制台",
        markers=("control.refresh", "control.card.", "控制"),
    ),
    WalkScreen(
        screen_id="devices",
        title="设备",
        entry="设备",
        markers=("devices.addButton", "devices.scanQrButton", "设备"),
        parent="control",
    ),
    WalkScreen(
        screen_id="agent",
        title="Agent",
        entry="Agent",
        markers=("home.agentSelectorButton", "Agent", "智能体"),
        parent="control",
    ),
    WalkScreen(
        screen_id="model",
        title="模型",
        entry="模型",
        markers=("模型", "Model", "brain"),
        parent="control",
    ),
    WalkScreen(
        screen_id="supervision",
        title="监督",
        entry="监督",
        markers=("supervisor", "监督", "Supervisor"),
        parent="control",
    ),
    WalkScreen(
        screen_id="settings",
        title="设置",
        entry="设置",
        markers=("settings.address", "settings.developerDiagnostics", "设置"),
    ),
)

SCREEN_BY_ID = {screen.screen_id: screen for screen in SCREENS}
REQUIRED_SCREEN_IDS = tuple(screen.screen_id for screen in SCREENS)


def validate_contract() -> list[str]:
    """Return contract problems; an empty list means the contract is usable."""
    problems: list[str] = []
    ids = [screen.screen_id for screen in SCREENS]
    if len(ids) != len(set(ids)):
        problems.append("screen identifiers must be unique")
    if len(SCREENS) != 8:
        problems.append(f"expected eight screens, found {len(SCREENS)}")
    for screen in SCREENS:
        if not screen.entry:
            problems.append(f"{screen.screen_id}: entry label is empty")
        if not screen.markers:
            problems.append(f"{screen.screen_id}: no assertion markers")
        if screen.parent is not None and screen.parent not in SCREEN_BY_ID:
            problems.append(f"{screen.screen_id}: unknown parent {screen.parent}")
    return problems


def screen_order() -> tuple[str, ...]:
    return REQUIRED_SCREEN_IDS
