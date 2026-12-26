# scripts/audit_cross_dataset_dups.py
"""Cross-dataset deduplication & overlap audit (Phase C).
Checks canonical stem and 64-bit dHash overlap (both raw image and letterbox 224)
between a base dataset (e.g. kattab_segmented) and a newly added dataset (e.g. laeni_hf).
"""
import argparse
import json
import re
from collections import defaultdict
from pathlib import Path
from PIL import Image

IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".bmp", ".webp"}


def canonical_stem(p: Path) -> str:
    s = p.stem.lower()
    s = re.sub(r"_jpg\.rf\.[0-9a-f]+$", "", s)
    s = re.sub(r"\.rf\.[0-9a-f]+$", "", s)
    s = re.sub(r"_aug\d+$", "", s)
    return s


def dhash(im: Image.Image, hash_size: int = 8) -> int:
    g = im.convert("L").resize((hash_size + 1, hash_size), Image.BILINEAR)
    px = list(g.get_flattened_data() if hasattr(g, "get_flattened_data") else g.getdata())
    bits = 0
    for r in range(hash_size):
        s = r * (hash_size + 1)
        for c in range(hash_size):
            bits = (bits << 1) | (1 if px[s + c] > px[s + c + 1] else 0)
    return bits


def letterbox_square(im: Image.Image, size: int = 224) -> Image.Image:
    w, h = im.size
    sc = size / max(1, max(w, h))
    nw, nh = max(1, min(size, int(round(w * sc)))), max(1, min(size, int(round(h * sc))))
    canvas = Image.new("RGB", (size, size), (128, 128, 128))
    canvas.paste(im.resize((nw, nh), Image.BILINEAR), ((size - nw) // 2, (size - nh) // 2))
    return canvas


def index_dataset(images_dir: Path, use_json_bbox: bool = False):
    rows = []
    counts = defaultdict(int)
    stems = defaultdict(set)
    for cls_dir in sorted(d for d in images_dir.iterdir() if d.is_dir()):
        for f in sorted(cls_dir.iterdir()):
            if not f.is_file() or f.suffix.lower() not in IMAGE_EXTS:
                continue
            counts[cls_dir.name] += 1
            stems[cls_dir.name].add(canonical_stem(f))
            try:
                with Image.open(f) as im:
                    rgb = im.convert("RGB")
                    if use_json_bbox:
                        jp = f.with_suffix(".json")
                        if jp.exists():
                            data = json.loads(jp.read_text(encoding="utf-8"))
                            xs, ys = [], []
                            for sh in data.get("shapes", []):
                                for pt in sh.get("points", []):
                                    if len(pt) >= 2:
                                        xs.append(float(pt[0])); ys.append(float(pt[1]))
                            if xs and ys:
                                w, h = rgb.size
                                x0, x1 = max(0.0, min(xs)), min(float(w), max(xs))
                                y0, y1 = max(0.0, min(ys)), min(float(h), max(ys))
                                px, py = (x1 - x0) * 0.12, (y1 - y0) * 0.12
                                rgb = rgb.crop((int(max(0, x0 - px)), int(max(0, y0 - py)),
                                                int(min(w, x1 + px)), int(min(h, y1 + py))))
                    rows.append((cls_dir.name, f.name, canonical_stem(f), dhash(rgb), dhash(letterbox_square(rgb))))
            except Exception:
                continue
    return rows, dict(counts), {k: len(v) for k, v in stems.items()}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", type=str, default="datasets/kattab_segmented/images")
    parser.add_argument("--candidate", type=str, default="datasets/laeni_hf/images")
    parser.add_argument("--max-hamming", type=int, default=4)
    parser.add_argument("--out-json", type=str, default="datasets/candidates/laeni_overlap_audit.json")
    args = parser.parse_args()

    root = Path(__file__).resolve().parent.parent
    base_rows, base_counts, base_stems = index_dataset(root / args.base, use_json_bbox=True)
    cand_rows, cand_counts, cand_stems = index_dataset(root / args.candidate, use_json_bbox=False)

    base_stem_map = defaultdict(list)
    for cls, name, st, h_raw, h_lb in base_rows:
        base_stem_map[st].append((cls, name))

    stem_hits = 0
    dhash_hits = defaultdict(int)
    examples = []
    for cls, name, st, h_raw, h_lb in cand_rows:
        if st in base_stem_map:
            stem_hits += 1
        matched_any = False
        for bcls, bname, _, bh_raw, bh_lb in base_rows:
            d = min((h_raw ^ bh_raw).bit_count(), (h_lb ^ bh_lb).bit_count())
            if d <= args.max_hamming:
                matched_any = True
                if len(examples) < 10:
                    examples.append({"cand_cls": cls, "cand": name, "base_cls": bcls, "base": bname, "min_hamming": d})
                break
        if matched_any:
            dhash_hits[cls] += 1

    report = {
        "base_counts": base_counts,
        "base_unique_stems": base_stems,
        "candidate_counts": cand_counts,
        "candidate_unique_stems": cand_stems,
        "max_hamming": args.max_hamming,
        "stem_overlap_count": stem_hits,
        "candidate_dhash_overlap_by_class": dict(dhash_hits),
        "examples": examples,
    }
    print(json.dumps(report, indent=2))
    out_p = root / args.out_json
    out_p.parent.mkdir(parents=True, exist_ok=True)
    out_p.write_text(json.dumps(report, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
