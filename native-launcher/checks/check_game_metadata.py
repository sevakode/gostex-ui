"""Check offline attribution separately from artwork actually packaged with GOSTEX."""
import hashlib
import json
import re
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[2]
ASSETS = ROOT / "native-launcher/app/src/main/assets"
CURATED = ROOT / "native-launcher/tools/curated-descriptions.json"
LANGUAGES = ("en", "ru", "es")
ART_FOLDERS = {
    "box-art scan": "Named_Boxarts",
    "European box-art scan": "Named_Boxarts",
    "gameplay screenshot": "Named_Snaps",
    "title-screen image": "Named_Titles",
}


def require(condition, message="Invalid metadata structure"):
    if not condition:
        raise ValueError(message)


def unique_object(pairs):
    result = dict(pairs)
    require(len(result) == len(pairs), "Duplicate metadata field")
    return result


def load(directory, name, kind):
    try:
        data = json.loads((directory / name).read_text(encoding="utf-8"), object_pairs_hook=unique_object)
        require(isinstance(data, kind) and data)
        return data
    except (OSError, ValueError, RecursionError):
        raise ValueError("Invalid " + name) from None


def text(value):
    require(isinstance(value, str) and value.strip(), "Expected non-empty metadata text")
    value.encode("utf-8")
    return value


def game_key(row):
    require(isinstance(row, dict))
    return text(row["platform"]) + "|" + text(row["title"])


def https(value):
    require(not re.search(r"[\s\x00-\x1f\x7f\\]|%(?![\da-fA-F]{2})", text(value)), "Invalid URL")
    try:
        url = urlsplit(value)
    except ValueError:
        raise ValueError("Invalid metadata URL") from None
    require(url.scheme == "https" and url.hostname and url.netloc == url.hostname
            and url.path.startswith("/") and len(url.path) > 1, "Invalid HTTPS source")
    return url


def check_description(language, row):
    required = {"language", "title", "text", "url", "authors", "modified", "license", "licenseUrl"}
    require(isinstance(row, dict) and required <= row.keys()
            and row.keys() <= required | {"sourceName", "sourceLanguage", "adaptation", "revisionUrl"})
    require(row["language"] == language and type(row["modified"]) is bool, "Invalid description locale")
    text(row["text"])
    text(row["title"])
    url = https(row["url"])
    if row["modified"]:
        text(row["adaptation"])
        origin = text(row["sourceLanguage"])
        require(origin in (*LANGUAGES, "ja") and "sourceName" in row, "Invalid adaptation source")
    else:
        require(not row.keys() & {"adaptation", "sourceLanguage", "revisionUrl"})
        origin = language

    if row.get("sourceName", "Wikipedia") == "Wikipedia":
        require(url.netloc == origin + ".wikipedia.org" and re.fullmatch(r"/wiki/.+", url.path)
                and not url.query, "Invalid Wikipedia article")
        credit = "Wikipedia contributors" + ("; GOSTEX adaptation" if row["modified"] else "")
        require(row["authors"] == credit and row["license"] == "CC BY-SA 4.0"
                and row["licenseUrl"] == "https://creativecommons.org/licenses/by-sa/4.0/",
                "Invalid Wikipedia attribution")
        if "revisionUrl" in row:
            revision = https(row["revisionUrl"])
            require(revision.netloc == url.netloc and revision.path == "/w/index.php"
                    and revision.fragment == url.fragment
                    and re.fullmatch(r"oldid=[1-9][0-9]*", revision.query), "Invalid Wikipedia revision")
    else:
        require(row["sourceName"] == "GameFAQs" and url.netloc == "gamefaqs.gamespot.com"
                and re.fullmatch(r"/[a-z0-9-]+/[0-9]+-[a-z0-9-]+/data", url.path)
                and not url.query and not url.fragment and "revisionUrl" not in row
                and row["modified"] and origin == "en" and row["authors"] == "GOSTEX summary of bibliographic facts"
                and row["license"] == row["licenseUrl"] == "", "Invalid GameFAQs factual summary")


def check_media(directory, path, item, games):
    require(re.fullmatch(r"media/[A-Za-z0-9_-]+\.png", path), "Invalid artwork path")
    required = {"sourceName", "url", "kind", "copyright", "sha256", "gitBlobSha"}
    require(isinstance(item, dict) and required <= item.keys() <= required | {"game", "platform"})
    require(item["sourceName"] == "libretro-thumbnails" and text(item["kind"]) in ART_FOLDERS)
    text(item["copyright"])
    if "game" in item or "platform" in item or path.startswith("media/metadata-"):
        title = text(item["game"])
        require(any(game["title"] == title and game["platform"] == item.get("platform", game["platform"])
                    for game in games), "Unknown artwork target")
    url = https(item["url"])
    require(url.netloc == "github.com" and not url.query and not url.fragment and re.fullmatch(
        r"/libretro-thumbnails/[A-Za-z0-9_-]+/blob/[a-f0-9]{40}/" + ART_FOLDERS[item["kind"]] + r"/[^/]+\.png",
        url.path), "Invalid pinned artwork source")
    require(re.fullmatch("[a-f0-9]{64}", text(item["sha256"]))
            and re.fullmatch("[a-f0-9]{40}", text(item["gitBlobSha"])), "Invalid artwork digest")
    file = directory / path
    require(not file.parent.is_symlink() and not file.is_symlink(), "Unexpected artwork symlink")
    try:
        data = file.read_bytes()
    except FileNotFoundError:
        return False
    require(hashlib.sha256(data).hexdigest() == item["sha256"], "Artwork SHA-256 mismatch")
    header = f"blob {len(data)}\0".encode()
    require(hashlib.sha1(header + data).hexdigest() == item["gitBlobSha"], "Artwork Git blob mismatch")
    return True


def check_aliases(aliases, keys, media):
    seen = set()
    sources = {row["url"] for row in media.values()}
    for alias in aliases:
        require(game_key(alias) in keys and set(alias) == {"platform", "title", "alias", "source", "scope"},
                "Invalid alias target")
        text(alias["scope"])
        identity = alias["platform"], text(alias["alias"]).strip().casefold()
        require(identity not in seen, "Duplicate platform alias")
        seen.add(identity)
        url = https(alias["source"])
        require((url.netloc == "en.wikipedia.org" and re.fullmatch("/wiki/.+", url.path) and not url.query)
                or (url.netloc == "superfamicom.org" and re.fullmatch("/info/[a-z0-9-]+", url.path) and not url.query)
                or alias["source"] in sources, "Invalid alias source")


def validate_metadata(assets_dir: Path) -> dict:
    """Validate without writing a report or exposing input values in exceptions."""
    try:
        return _validate(assets_dir)
    except (KeyError, TypeError, OSError, UnicodeError, RecursionError):
        raise ValueError("Malformed game metadata") from None


def _validate(directory):
    games = load(directory, "catalog.json", list)
    descriptions = load(directory, "descriptions.json", dict)
    media = load(directory, "media-sources.json", dict)
    aliases = load(directory, "metadata-aliases.json", list)
    real = []
    for game in games:
        game_key(game)
        require(type(game.get("demo", False)) is bool)
        if not game.get("demo"):
            real.append(game)
        if "description" in game or "descriptionSource" in game:
            text(game["description"])
            source = https(game["descriptionSource"])
            require(source.netloc in {"www.nintendo.com", "www.square-enix-games.com"}
                    and not source.query and not source.fragment, "Invalid fallback source")
    keys = {game_key(game) for game in real}
    require(len(keys) == len(real) and descriptions.keys() <= keys, "Invalid description target")
    reviewed = load(CURATED.parent, CURATED.name, dict)
    for key, locales in descriptions.items():
        require(isinstance(locales, dict) and locales.keys() == set(LANGUAGES), "Missing or unexpected language")
        for language, row in locales.items():
            check_description(language, row)
            expected = reviewed.get(key, {}).get(language, {})
            if "revisionUrl" in row or "revisionUrl" in expected:
                require(row == expected, "Revision does not match reviewed description")

    verified = {path for path, item in media.items() if check_media(directory, path, item, real)}
    for game in real:
        for field in ("cover", "scene"):
            require(game[field] == "" or game[field] in verified, "Missing attributed catalog artwork")
    check_aliases(aliases, keys, media)
    missing = [game["title"] for game in real if game_key(game) not in descriptions]
    return {
        "updatedAtUtc": datetime.now(timezone.utc).isoformat(),
        "scope": "Offline attribution for non-demo catalog titles. No ROM identification or online checks.",
        "before": {"games": 70, "descriptions": 53, "locales": {"en": 53, "ru": 36, "es": 35}, "artwork": 61},
        "after": {
            "games": len(real), "descriptions": len(descriptions),
            "locales": {lang: sum(lang in row for row in descriptions.values()) for lang in LANGUAGES},
            "artwork": sum(bool(game["cover"]) for game in real),
            "attributedMediaFiles": len(media), "mediaFilesVerified": len(verified),
            "historicalMediaRecords": len(media) - len(verified), "aliases": len(aliases),
        },
        "missingDescriptions": missing,
        "missingArtwork": [game["title"] for game in real if not game["cover"]],
        "limitations": [
            "Historical attribution records do not imply bundled or licensed artwork.",
            "Edition summaries may differ from fan translations or modifications.",
        ],
        "checks": "Credits, source URLs, language, adaptations, aliases and pinned artwork records. "
                  "SHA-256 and Git blob verified only for files present.",
    }


if __name__ == "__main__":
    try:
        report = validate_metadata(ASSETS)
    except ValueError as exc:
        raise SystemExit(f"FAIL: {exc}") from None
    out = ROOT / ".reports/metadata-coverage/coverage.json"
    out.parent.mkdir(exist_ok=True, parents=True)
    out.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report["after"], ensure_ascii=False))
    print("Missing descriptions/artwork:", len(report["missingDescriptions"]), len(report["missingArtwork"]))
    print("PASS", out)
