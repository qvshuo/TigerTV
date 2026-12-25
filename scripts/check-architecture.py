from json import loads
from pathlib import Path
import re
from subprocess import check_output

root = Path(__file__).resolve().parents[1]
files = check_output(["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"], cwd=root).decode().split("\0")
domain = "core/src/commonMain/kotlin/art/anjing/tigertv/domain/"
active = ("android-tv/", "core/", "cli/", "web/", ".github/workflows/")
collections = {item["collection"] for item in loads((root / "shared/douban-categories.json").read_text())}
defaults = loads((root / "shared/product-defaults.json").read_text())
config_apis = {site["api"] for site in loads((root / "shared/LunaTV-config.json").read_text())["api_site"].values()}
infrastructure = (
    "art.anjing.tigertv.core.", "io.ktor.", "kotlinx.coroutines.", "java.", "javax.",
    "android.", "androidx.", "okhttp3.", "kotlinx.io.",
)
default_patterns = {}
for key, value in defaults.items():
    if isinstance(value, bool):
        default_patterns[key] = re.compile(
            rf'(?:getBoolean\(\s*["\']{re.escape(key)}["\']\s*,\s*(?:true|false)\s*\)'
            rf'|\b{re.escape(key)}\s*[:=]\s*(?:true|false)\b)'
        )
    elif key == "searchHistoryLimit":
        default_patterns[key] = re.compile(
            r'(?:\bsearchHistoryLimit\s*[:=]\s*\d+|\bMAX_SEARCH_HISTORY\s*=\s*\d+)'
        )
    elif key in {"hlsPrefetchSegments", "hlsPrefetchConcurrency", "forwardBufferSeconds", "maxResponseBytes"}:
        default_patterns[key] = re.compile(rf'\b{re.escape(key)}\s*[:=]\s*\d+')
errors = []

def is_test_file(path):
    module, directory, *rest = path.parts
    if module == "web":
        return directory in {"test", "tests"} or path.stem.endswith((".test", ".spec"))
    if directory != "src" or len(rest) < 2:
        return False
    source_set = rest[0]
    return source_set == "test" or source_set.endswith(("Test", "Tests")) or re.match(r"(?:test|androidTest)[A-Z]", source_set) is not None


for name in files:
    path = Path(name)
    if not (root / path).is_file():
        continue
    if not name.startswith(active) or path.suffix not in {".kt", ".kts", ".ts", ".svelte", ".mjs", ".yml", ".yaml"}:
        continue
    if is_test_file(path):
        continue
    text = (root / path).read_text()
    if name.startswith(domain) and "art.anjing.tigertv.core." in text:
        errors.append(f"{name}: Domain depends on Core")
    if name.startswith(domain):
        for imported in re.findall(r"^\s*import\s+([\w.]+)", text, re.MULTILINE):
            if imported.startswith(infrastructure):
                errors.append(f"{name}: Domain imports infrastructure package {imported}")
                break
    if name.startswith("core/src/") and "art.anjing.tigertv.ui." in text:
        errors.append(f"{name}: Core depends on Android UI")
    if name.startswith("web/"):
        for ref in re.findall(r"""(?:from\s+|import\s*\(?\s*)['"](\.[^'"]+)['"]""", text):
            target = (root / path.parent / ref).resolve().relative_to(root).as_posix()
            for area in ("common", "ui", "player/src", "player/server", "shelf/src", "shelf/server"):
                if not name.startswith(f"web/{area}/"):
                    continue
                allowed = [f"web/{area}/", "web/common/", "shared/"]
                if area.endswith("/src"):
                    allowed.append("web/ui/")
                if not target.startswith(tuple(allowed)):
                    errors.append(f"{name}: unexpected dependency on {target}")
    if any(
        f'"{collection}"' in text or f"'{collection}'" in text for collection in collections
    ):
        errors.append(f"{name}: use shared/douban-categories.json")
    if name.startswith(("android-tv/src/main/", "core/src/commonMain/", "cli/src/", "web/player/src/")):
        for key, pattern in default_patterns.items():
            if pattern.search(text):
                errors.append(f"{name}: use shared/product-defaults.json for {key}")
                break

snapshot = loads((root / "web/player/src/douban-snapshot.json").read_text())
if set(snapshot["categories"]) != collections:
    errors.append("Web recommendation snapshot keys differ from the shared categories")

dockerfile = (root / "web/player/Dockerfile").read_text()
if "COPY shared/ /app/shared/" not in dockerfile.rsplit("\nFROM ", 1)[-1]:
    errors.append("web/player/Dockerfile must copy shared/ into runtime stage")

for api in config_apis:
    if not api.startswith("https://") or "url=" in api:
        errors.append("Default metadata sources must use direct HTTPS endpoints")

if errors:
    raise SystemExit("\n".join(errors))
