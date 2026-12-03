#!/usr/bin/env python3
"""Apply the Kotlin/Native portability fixes to a NuvioPlusIPTV-Mobile checkout.

Idempotent and line-shift tolerant: safe to run on every upstream sync. Exits non-zero when a
known JVM-only construct remains, so the macOS build is not started on code that cannot compile.
"""
from __future__ import annotations

import os
import sys
from pathlib import Path

ROOT = Path(os.environ.get("IOS_BUILD_ROOT", Path(__file__).resolve().parents[1])).resolve()
SRC = ROOT / "composeApp" / "src"
COMMON = SRC / "commonMain"
IOS_MAIN = SRC / "iosMain"
IOS_FULL = SRC / "iosFull"
FULL_COMMON = SRC / "fullCommonMain"

changed: list[str] = []


def note(message: str) -> None:
    changed.append(message)


def read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


def write(path: Path, text: str) -> None:
    if read(path) != text:
        path.write_text(text, encoding="utf-8")


def replace(path: Path, old: str, new: str, label: str) -> bool:
    if not path.exists():
        return False
    text = read(path)
    if old not in text:
        return False
    write(path, text.replace(old, new))
    note(f"{label}: {path.relative_to(ROOT)}")
    return True


def commented(text: str, index: int) -> bool:
    line_start = text.rfind("\n", 0, index) + 1
    prefix = text[line_start:index].lstrip()
    return prefix.startswith("//") or prefix.startswith("*") or prefix.startswith("/*")


def split_args(args: str) -> tuple[str, str] | None:
    depth = 0
    quote: str | None = None
    for i, ch in enumerate(args):
        if quote:
            if ch == quote and (i == 0 or args[i - 1] != "\\"):
                quote = None
        elif ch in "\"'":
            quote = ch
        elif ch in "([{":
            depth += 1
        elif ch in ")]}":
            depth -= 1
        elif ch == "," and depth == 0:
            return args[:i].strip(), args[i + 1:].strip()
    return None


def fix_put_if_absent(path: Path) -> None:
    """Map.putIfAbsent(k, v) -> Map.getOrPut(k) { v } (JVM-only API)."""
    text = read(path)
    if "putIfAbsent(" not in text:
        return
    out: list[str] = []
    cursor = 0
    while True:
        at = text.find("putIfAbsent(", cursor)
        if at < 0:
            out.append(text[cursor:])
            break
        if commented(text, at):
            out.append(text[cursor:at + len("putIfAbsent(")])
            cursor = at + len("putIfAbsent(")
            continue
        start = at
        while start > 0 and (text[start - 1].isalnum() or text[start - 1] in "_.]"):
            start -= 1
        receiver = text[start:at]
        open_at = at + len("putIfAbsent(")
        depth = 1
        quote: str | None = None
        i = open_at
        while i < len(text) and depth > 0:
            ch = text[i]
            if quote:
                if ch == quote and text[i - 1] != "\\":
                    quote = None
            elif ch in "\"'":
                quote = ch
            elif ch == "(":
                depth += 1
            elif ch == ")":
                depth -= 1
            i += 1
        parts = split_args(text[open_at:i - 1])
        if parts is None:
            out.append(text[cursor:i])
            cursor = i
            continue
        key, value = parts
        out.append(text[cursor:start])
        out.append(f"{receiver}getOrPut({key}) {{ {value} }}")
        cursor = i
    new = "".join(out)
    if new != text:
        write(path, new)
        note(f"putIfAbsent -> getOrPut: {path.relative_to(ROOT)}")


def fix_common() -> None:
    for path in sorted(COMMON.rglob("*.kt")):
        fix_put_if_absent(path)

    replace(
        COMMON / "kotlin/com/nuvio/app/features/livetv/data/LiveTvRepository.kt",
        "g.toSortedMap().entries",
        "g.entries.sortedBy { it.key }",
        "toSortedMap",
    )

    extras = COMMON / "kotlin/com/nuvio/app/features/livetv/sports/SportsExtras.kt"
    replace(extras, "val keep = sortedSetOf(0, 1, 2)", "val keep = mutableSetOf(0, 1, 2)", "sortedSetOf keep")
    replace(
        extras,
        "return keep.filter { it in rows.indices }.map { rows[it] }.take(limit)",
        "return keep.sorted().filter { it in rows.indices }.map { rows[it] }.take(limit)",
        "sorted keep order",
    )

    feeds = COMMON / "kotlin/com/nuvio/app/features/livetv/sports/SportsFeeds.kt"
    replace(
        feeds,
        "val years = sortedSetOf(span.first.take(4).toInt(), span.second.take(4).toInt())",
        "val years = mutableSetOf(span.first.take(4).toInt(), span.second.take(4).toInt())",
        "sortedSetOf years",
    )
    replace(feeds, "        for (y in years) {", "        for (y in years.sorted()) {", "years sorted order")

    replace(
        COMMON / "kotlin/com/nuvio/app/features/livetv/sports/SportsWatchPolicy.kt",
        "if (rules.permitsAddon(channel)) putIfAbsent(channel.key, channel)",
        "if (rules.permitsAddon(channel)) getOrPut(channel.key) { channel }",
        "sports watch putIfAbsent",
    )

    network = COMMON / "kotlin/com/nuvio/app/features/livetv/record/NetworkLibrary.kt"
    if network.exists():
        text = read(network)
        if "synchronized(seen)" in text:
            if "import kotlinx.atomicfu.locks.SynchronizedObject" not in text:
                text = text.replace(
                    "import kotlin.concurrent.Volatile",
                    "import kotlin.concurrent.Volatile\nimport kotlinx.atomicfu.locks.SynchronizedObject\nimport kotlinx.atomicfu.locks.synchronized",
                )
            if "private val seenLock" not in text:
                text = text.replace(
                    "    private val seen = HashMap<String, Seen>()",
                    "    private val seen = HashMap<String, Seen>()\n    private val seenLock = SynchronizedObject()",
                )
            text = text.replace("synchronized(seen)", "synchronized(seenLock)")
            write(network, text)
            note("atomicfu lock: NetworkLibrary.kt")


def ensure_dispatchers() -> None:
    wanted = {
        COMMON / "kotlin/com/nuvio/app/core/concurrent/AppDispatchers.kt": """package com.nuvio.app.core.concurrent

import kotlinx.coroutines.CoroutineDispatcher

/** `Dispatchers.IO` is JVM-only; Android keeps the IO pool, other platforms use Default. */
internal expect val appIoDispatcher: CoroutineDispatcher
""",
        SRC / "androidMain/kotlin/com/nuvio/app/core/concurrent/AppDispatchers.android.kt": """package com.nuvio.app.core.concurrent

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val appIoDispatcher: CoroutineDispatcher = Dispatchers.IO
""",
        IOS_MAIN / "kotlin/com/nuvio/app/core/concurrent/AppDispatchers.ios.kt": """package com.nuvio.app.core.concurrent

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val appIoDispatcher: CoroutineDispatcher = Dispatchers.Default
""",
    }
    for path, text in wanted.items():
        if not path.exists():
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding="utf-8")
            note(f"new dispatcher file: {path.relative_to(ROOT)}")


def fix_dispatchers_io() -> None:
    for base in (COMMON, IOS_MAIN, IOS_FULL, FULL_COMMON):
        if not base.exists():
            continue
        for path in sorted(base.rglob("*.kt")):
            if path.name.startswith("AppDispatchers."):
                continue
            text = read(path)
            if "Dispatchers.IO" not in text:
                continue
            text = text.replace("Dispatchers.IO", "appIoDispatcher")
            if "import com.nuvio.app.core.concurrent.appIoDispatcher" not in text:
                first_import = text.find("\nimport ")
                text = text[:first_import + 1] + "import com.nuvio.app.core.concurrent.appIoDispatcher\n" + text[first_import + 1:]
            if "Dispatchers." not in text:
                text = text.replace("import kotlinx.coroutines.Dispatchers\n", "")
            write(path, text)
            note(f"Dispatchers.IO -> appIoDispatcher: {path.relative_to(ROOT)}")


def fix_ios_actuals() -> None:
    # `secondsFromGMTForDate` is a member; importing it as a top-level symbol does not resolve.
    replace(
        IOS_MAIN / "kotlin/com/nuvio/app/features/livetv/data/LiveTvTimeZones.ios.kt",
        "import platform.Foundation.secondsFromGMTForDate\n",
        "",
        "NSTimeZone import",
    )

    replace(
        IOS_MAIN / "kotlin/com/nuvio/app/features/livetv/record/RecordingOptimizationPlatform.ios.kt",
        "actual fun unavailableReason(): String =",
        "actual fun unavailableReason(): String? =",
        "unavailableReason nullable",
    )

    # NSString normalization methods need their platform.Foundation member import. The iOS
    # recordings actual was missing it; other iOS files already import it.
    for base in (IOS_MAIN, IOS_FULL):
        if not base.exists():
            continue
        for path in base.rglob("*.kt"):
            text = read(path)
            additions: list[str] = []
            for symbol in ("precomposedStringWithCanonicalMapping", "precomposedStringWithCompatibilityMapping"):
                if f".{symbol}" in text and f"import platform.Foundation.{symbol}" not in text:
                    additions.append(symbol)
            if additions:
                first_import = text.find("\nimport ")
                imports = "".join(f"import platform.Foundation.{symbol}\n" for symbol in additions)
                text = text[:first_import + 1] + imports + text[first_import + 1:]
                write(path, text)
                note(f"{', '.join(additions)} import: {path.relative_to(ROOT)}")


def fix_ios_tabs() -> None:
    """Expose the shared Live TV screen in the iOS native tab bar.

    The iOS host hardcodes four tabs in NuvioAppTab; the Compose tab bar (Android) has Live TV
    but iOS never mapped it, so the screen exists without an entry point.
    """
    path = ROOT / "iosApp/iosApp/ContentView.swift"
    if not path.exists():
        return
    text = read(path)
    if "case liveTv" in text:
        return
    edits = [
        (
            '    case library = "Library"\n',
            '    case library = "Library"\n    case liveTv = "LiveTv"\n',
        ),
        (
            '    var fallbackTitle: String {\n        String(localized: String.LocalizationValue(rawValue))\n    }',
            '    var fallbackTitle: String {\n        if self == .liveTv { return "Live TV" }\n        return String(localized: String.LocalizationValue(rawValue))\n    }',
        ),
        (
            '        case "library": return .library\n',
            '        case "library": return .library\n        case "livetv", "live tv": return .liveTv\n',
        ),
        (
            '        case .library: return "NuvioTabLibrary"\n',
            '        case .library: return "NuvioTabLibrary"\n        case .liveTv: return "NuvioTabLiveTv"\n',
        ),
        (
            '        case .library: return "rectangle.stack.fill"\n',
            '        case .library: return "rectangle.stack.fill"\n        case .liveTv: return "tv.fill"\n',
        ),
        (
            '    let libraryCoordinator = TabNavigationCoordinator()\n',
            '    let libraryCoordinator = TabNavigationCoordinator()\n    let liveTvCoordinator = TabNavigationCoordinator()\n',
        ),
        (
            '        [homeCoordinator, searchCoordinator, libraryCoordinator, settingsCoordinator]',
            '        [homeCoordinator, liveTvCoordinator, searchCoordinator, libraryCoordinator, settingsCoordinator]',
        ),
        (
            '        case .library: return libraryCoordinator\n',
            '        case .library: return libraryCoordinator\n        case .liveTv: return liveTvCoordinator\n',
        ),
    ]
    for old, new in edits:
        if old not in text:
            raise RuntimeError(f"Live TV tab anchor not found in ContentView.swift: {old!r}")
        text = text.replace(old, new, 1)
    write(path, text)
    note("Live TV tab in the iOS native tab bar")


def fix_ios_live_tv_files() -> None:
    """Replace the iOS Live TV storage stub with the Application Support implementation."""
    template = ROOT / ".ios-build/LiveTvFiles.ios.kt"
    target = IOS_MAIN / "kotlin/com/nuvio/app/features/livetv/data/LiveTvFiles.ios.kt"
    if not template.exists():
        raise RuntimeError("missing .ios-build/LiveTvFiles.ios.kt")
    text = template.read_text(encoding="utf-8")
    current = target.read_text(encoding="utf-8") if target.exists() else ""
    if current != text:
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text, encoding="utf-8")
        note(f"iOS Live TV storage: {target.relative_to(ROOT)}")


def fix_ios_sports() -> None:
    """Replace the iOS Sports feed stub with a real Ktor-backed reader."""
    template = ROOT / ".ios-build/SportsPlatform.ios.kt"
    target = IOS_MAIN / "kotlin/com/nuvio/app/features/livetv/sports/SportsPlatform.ios.kt"
    if not template.exists():
        raise RuntimeError("missing .ios-build/SportsPlatform.ios.kt")
    text = template.read_text(encoding="utf-8")
    current = target.read_text(encoding="utf-8") if target.exists() else ""
    if current != text:
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text, encoding="utf-8")
        note(f"iOS Sports feed reader: {target.relative_to(ROOT)}")


def fix_ios_live_tv_preferences() -> None:
    """Install Live TV preference persistence on iOS (NSUserDefaults) and start it at launch."""
    template = ROOT / ".ios-build/LiveTvPreferencesIos.kt"
    target = ROOT / "composeApp/src/iosMain/kotlin/com/nuvio/app/features/livetv/LiveTvPreferencesIos.kt"
    text = template.read_text(encoding="utf-8")
    current = target.read_text(encoding="utf-8") if target.exists() else ""
    if current != text:
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text, encoding="utf-8")
        note(f"iOS Live TV preferences: {target.relative_to(ROOT)}")

    controller = IOS_MAIN / "kotlin/com/nuvio/app/MainViewController.kt"
    if controller.exists():
        text = read(controller)
        changed = False
        if "import com.nuvio.app.features.livetv.LiveTvPreferencesIos" not in text:
            text = text.replace(
                "import com.nuvio.app.features.autosync.AutoSyncPreferencesIos",
                "import com.nuvio.app.features.autosync.AutoSyncPreferencesIos\nimport com.nuvio.app.features.livetv.LiveTvPreferencesIos",
            )
            changed = True
        if "LiveTvPreferencesIos.initialize()" not in text:
            text = text.replace(
                "    AutoSyncPreferencesIos.initialize()",
                "    AutoSyncPreferencesIos.initialize()\n    LiveTvPreferencesIos.initialize()",
            )
            changed = True
        if changed:
            write(controller, text)
            note("iOS Live TV preferences launch hook")


def verify() -> list[str]:
    problems: list[str] = []
    for base in (COMMON, IOS_MAIN, IOS_FULL, FULL_COMMON):
        if not base.exists():
            continue
        for path in base.rglob("*.kt"):
            if path.name.startswith("AppDispatchers."):
                continue
            text = read(path)
            rel = path.relative_to(ROOT)
            if ".putIfAbsent(" in text:
                problems.append(f"putIfAbsent remains: {rel}")
            if ".toSortedMap(" in text:
                problems.append(f"toSortedMap remains: {rel}")
            if "sortedSetOf(" in text:
                problems.append(f"sortedSetOf remains: {rel}")
            if "Dispatchers.IO" in text:
                problems.append(f"Dispatchers.IO remains: {rel}")
            if "synchronized(" in text and "atomicfu.locks" not in text:
                problems.append(f"plain synchronized remains: {rel}")
            if "import platform.Foundation.secondsFromGMTForDate" in text:
                problems.append(f"invalid NSTimeZone import: {rel}")
            for symbol in ("precomposedStringWithCanonicalMapping", "precomposedStringWithCompatibilityMapping"):
                if f".{symbol}" in text and f"import platform.Foundation.{symbol}" not in text:
                    problems.append(f"missing {symbol} import: {rel}")
    prefs = ROOT / "composeApp/src/iosMain/kotlin/com/nuvio/app/features/livetv/LiveTvPreferencesIos.kt"
    if not prefs.exists() or "LiveTvPreferencesIos" not in read(prefs):
        problems.append("iOS Live TV preference persistence missing")
    controller = IOS_MAIN / "kotlin/com/nuvio/app/MainViewController.kt"
    if controller.exists() and "LiveTvPreferencesIos.initialize()" not in read(controller):
        problems.append("iOS Live TV preferences launch hook missing")
    sports_platform = IOS_MAIN / "kotlin/com/nuvio/app/features/livetv/sports/SportsPlatform.ios.kt"
    if sports_platform.exists():
        text = read(sports_platform)
        if "Nuvio iOS Sports feed reader" not in text:
            problems.append("iOS Sports feed reader not applied")
        if "Sports feeds aren't available on this platform yet" in text:
            problems.append("iOS Sports feed reader still stubbed")
    live_tv_files = IOS_MAIN / "kotlin/com/nuvio/app/features/livetv/data/LiveTvFiles.ios.kt"
    if live_tv_files.exists():
        text = read(live_tv_files)
        if "Nuvio iOS Live TV storage" not in text:
            problems.append("iOS Live TV storage implementation not applied")
        if "Live TV isn't available on this platform yet" in text:
            problems.append("iOS Live TV storage still stubbed")
    content = ROOT / "iosApp/iosApp/ContentView.swift"
    if content.exists() and "case liveTv" not in read(content):
        problems.append("Live TV tab missing from iosApp ContentView.swift")
    return problems


def main() -> int:
    fix_common()
    ensure_dispatchers()
    fix_dispatchers_io()
    fix_ios_actuals()
    fix_ios_tabs()
    fix_ios_live_tv_files()
    fix_ios_sports()
    fix_ios_live_tv_preferences()
    problems = verify()
    if changed:
        print("Applied:")
        for item in changed:
            print("  -", item)
    else:
        print("No changes needed.")
    if problems:
        print("\nUnfixed portability problems:", file=sys.stderr)
        for problem in problems:
            print("  -", problem, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
