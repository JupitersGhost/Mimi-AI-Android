#!/usr/bin/env python3
"""
Catches missing Compose/AndroidX imports before Gradle does.

Brace-balance checks can't see an unresolved reference, which is how
"Unresolved reference 'clip'" reached a real build. This scans for symbols that
require an import, ignoring fully-qualified uses, member calls, wildcard
imports, and same-package declarations.

    python3 tools/check_imports.py

Exit code 1 if anything is missing.
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent / "app/src/main/java"

# Modifier extensions and other dotted calls: matched as `.name(`
DOTTED = {
    "clip": "androidx.compose.ui.draw.clip",
    "alpha": "androidx.compose.ui.draw.alpha",
    "background": "androidx.compose.foundation.background",
    "border": "androidx.compose.foundation.border",
    "clickable": "androidx.compose.foundation.clickable",
    "combinedClickable": "androidx.compose.foundation.combinedClickable",
    "horizontalScroll": "androidx.compose.foundation.horizontalScroll",
    "verticalScroll": "androidx.compose.foundation.verticalScroll",
    "imePadding": "androidx.compose.foundation.layout.imePadding",
    "fillMaxWidth": "androidx.compose.foundation.layout.fillMaxWidth",
    "fillMaxSize": "androidx.compose.foundation.layout.fillMaxSize",
    "fillMaxHeight": "androidx.compose.foundation.layout.fillMaxHeight",
    "padding": "androidx.compose.foundation.layout.padding",
    "size": "androidx.compose.foundation.layout.size",
    "height": "androidx.compose.foundation.layout.height",
    "width": "androidx.compose.foundation.layout.width",
    # NOTE: scope members like matchParentSize (BoxScope) and weight (Row/ColumnScope)
    # are deliberately absent — they need no import.
    "pointerInput": "androidx.compose.ui.input.pointer.pointerInput",
    "toArgb": "androidx.compose.ui.graphics.toArgb",
    "collectAsStateWithLifecycle": "androidx.lifecycle.compose.collectAsStateWithLifecycle",
}

# Bare identifiers: matched when NOT preceded by a dot (so fully-qualified use is ignored)
BARE = {
    "Row": "androidx.compose.foundation.layout.Row",
    "Column": "androidx.compose.foundation.layout.Column",
    "Box": "androidx.compose.foundation.layout.Box",
    "Spacer": "androidx.compose.foundation.layout.Spacer",
    "Arrangement": "androidx.compose.foundation.layout.Arrangement",
    "Alignment": "androidx.compose.ui.Alignment",
    "RoundedCornerShape": "androidx.compose.foundation.shape.RoundedCornerShape",
    "CircleShape": "androidx.compose.foundation.shape.CircleShape",
    "remember": "androidx.compose.runtime.remember",
    "mutableStateOf": "androidx.compose.runtime.mutableStateOf",
    "derivedStateOf": "androidx.compose.runtime.derivedStateOf",
    "LaunchedEffect": "androidx.compose.runtime.LaunchedEffect",
    "DisposableEffect": "androidx.compose.runtime.DisposableEffect",
    "rememberCoroutineScope": "androidx.compose.runtime.rememberCoroutineScope",
    "rememberScrollState": "androidx.compose.foundation.rememberScrollState",
    "rememberLazyListState": "androidx.compose.foundation.lazy.rememberLazyListState",
    "LocalContext": "androidx.compose.ui.platform.LocalContext",
    "LocalClipboardManager": "androidx.compose.ui.platform.LocalClipboardManager",
    "ContextCompat": "androidx.core.content.ContextCompat",
    "rememberLauncherForActivityResult": "androidx.activity.compose.rememberLauncherForActivityResult",
    "ActivityResultContracts": "androidx.activity.result.contract.ActivityResultContracts",
    "FilterChip": "androidx.compose.material3.FilterChip",
    "FloatingActionButton": "androidx.compose.material3.FloatingActionButton",
    "ExtendedFloatingActionButton": "androidx.compose.material3.ExtendedFloatingActionButton",
    "SnackbarHost": "androidx.compose.material3.SnackbarHost",
    "SnackbarHostState": "androidx.compose.material3.SnackbarHostState",
    "AlertDialog": "androidx.compose.material3.AlertDialog",
    "DropdownMenu": "androidx.compose.material3.DropdownMenu",
    "DropdownMenuItem": "androidx.compose.material3.DropdownMenuItem",
    "OutlinedTextField": "androidx.compose.material3.OutlinedTextField",
    "TextButton": "androidx.compose.material3.TextButton",
    "IconButton": "androidx.compose.material3.IconButton",
    "Switch": "androidx.compose.material3.Switch",
    "Checkbox": "androidx.compose.material3.Checkbox",
    "Slider": "androidx.compose.material3.Slider",
    "Canvas": "androidx.compose.foundation.Canvas",
    "Brush": "androidx.compose.ui.graphics.Brush",
    "Stroke": "androidx.compose.ui.graphics.drawscope.Stroke",
    "Offset": "androidx.compose.ui.geometry.Offset",
    "detectTapGestures": "androidx.compose.foundation.gestures.detectTapGestures",
    "detectDragGestures": "androidx.compose.foundation.gestures.detectDragGestures",
    "FlowRow": "androidx.compose.foundation.layout.FlowRow",
    "ExperimentalLayoutApi": "androidx.compose.foundation.layout.ExperimentalLayoutApi",
    # Project types — missed one of these (RouteMonitor) and it reached a build.
    "RouteMonitor": "com.chirasu.mimiai.network.RouteMonitor",
    "SpeechOutput": "com.chirasu.mimiai.util.SpeechOutput",
    "SpeechInput": "com.chirasu.mimiai.util.SpeechInput",
    "AvatarStore": "com.chirasu.mimiai.util.AvatarStore",
    "BuiltIns": "com.chirasu.mimiai.data.BuiltIns",
    "AppGraph": "com.chirasu.mimiai.AppGraph",
    "SearchCard": "com.chirasu.mimiai.ui.components.SearchCard",
    "ColorPickerDialog": "com.chirasu.mimiai.ui.components.ColorPickerDialog",
    "CharacterAvatar": "com.chirasu.mimiai.ui.components.CharacterAvatar",
    "PulseDot": "com.chirasu.mimiai.ui.components.PulseDot",
    "MarkdownMessage": "com.chirasu.mimiai.ui.components.MarkdownMessage",
    "MainBottomBar": "com.chirasu.mimiai.ui.components.MainBottomBar",
    "hexColor": "com.chirasu.mimiai.ui.hexColor",
}


def strip_comments_strings(src: str) -> str:
    out, i, n = [], 0, len(src)
    while i < n:
        if src.startswith('"""', i):
            j = src.find('"""', i + 3)
            i = (j + 3) if j >= 0 else n
            out.append(" ")
            continue
        c = src[i]
        if c == '"':
            i += 1
            while i < n and src[i] != '"':
                if src[i] == "\\":
                    i += 1
                i += 1
            i += 1
            out.append(" ")
            continue
        if src.startswith("//", i):
            j = src.find("\n", i)
            i = j if j >= 0 else n
            continue
        if src.startswith("/*", i):
            j = src.find("*/", i + 2)
            i = (j + 2) if j >= 0 else n
            continue
        out.append(c)
        i += 1
    return "".join(out)


def satisfied(imp: str, imports: set, pkg: str, body: str) -> bool:
    if imp in imports:
        return True
    if any(i.endswith(".*") and imp.startswith(i[:-1]) for i in imports):
        return True
    if imp.startswith(pkg + "."):
        return True
    simple = imp.rsplit(".", 1)[1]
    # locally declared with the same name
    return bool(re.search(r"\b(fun|val|var|class|object)\s+" + re.escape(simple) + r"\b", body))


def stray_token_scan(body: str, path) -> int:
    """
    Catches slipped keystrokes like `.size(26.dp)c`, which reach the compiler as
    "Expecting an element". A closing bracket immediately followed by an identifier
    character is not valid Kotlin in any context.
    """
    found = 0
    for n, line in enumerate(body.splitlines(), 1):
        for m in re.finditer(r"[)\]][A-Za-z_]", line):
            print(f"STRAY    {path}:{n}\n         {line.strip()[:90]}\n         "
                  f"unexpected {m.group()[1]!r} right after {m.group()[0]!r}")
            found += 1
    return found


def main() -> int:
    problems = 0
    for path in sorted(ROOT.rglob("*.kt")):
        raw = path.read_text(encoding="utf-8")
        body = strip_comments_strings(raw)
        imports = {
            line.strip()[len("import "):].strip()
            for line in raw.splitlines()
            if line.strip().startswith("import ")
        }
        pkg_lines = [l.split()[1] for l in raw.splitlines() if l.startswith("package ")]
        pkg = pkg_lines[0] if pkg_lines else ""

        problems += stray_token_scan(body, path.relative_to(ROOT))

        checks = [(rf"\.{re.escape(n)}\s*\(", imp) for n, imp in DOTTED.items()]
        # (?<![.\w]) => not fully qualified and not a suffix of a longer identifier
        checks += [(rf"(?<![.\w]){re.escape(n)}\b", imp) for n, imp in BARE.items()]

        for pattern, imp in checks:
            if not re.search(pattern, body):
                continue
            if satisfied(imp, imports, pkg, body):
                continue
            rel = path.relative_to(ROOT)
            print(f"MISSING  {rel}\n         needs: import {imp}")
            problems += 1

    print("\nClean." if not problems else f"\n{problems} problem(s).")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
