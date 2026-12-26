# scripts/preprocess_nail_data.py
"""Preprocess labeled nail disease images with strict anti-leakage hygiene:
1. Reads explicit per-image labels from class subfolders (<source>/images/<label>/*)
   or metadata.csv/labels.csv — never guesses labels from source folder name.
2. Supports LabelMe polygon JSON ROI bbox cropping (--use-polygon-bbox) with margin padding.
3. Deduplicates & groups near-duplicate images via 64-bit dHash (and filename base stem
   for Roboflow .rf.<hash> augmented variants) BEFORE splitting so copies never leak
   across train / validation / test.
4. Supports letterbox square padding (preserving proximal/distal nail anatomy) or center-crop.
5. Writes clean raw splits to datasets/split/{train,validation,test}/<class>/ and records the
   authoritative `split` column inside datasets/all_nail_data.csv (no pre-augmentation leakage!).
"""
import argparse
import csv
import hashlib
import json
import random
import re
import shutil
from collections import defaultdict
from pathlib import Path
from PIL import Image, ImageEnhance

IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".bmp", ".webp"}


def compute_dhash(img: Image.Image, hash_size: int = 8) -> int:
    gray = img.convert("L").resize((hash_size + 1, hash_size), Image.BILINEAR)
    px = list(gray.get_flattened_data() if hasattr(gray, "get_flattened_data") else gray.getdata())
    bits = 0
    for row in range(hash_size):
        row_start = row * (hash_size + 1)
        for col in range(hash_size):
            bits = (bits << 1) | (1 if px[row_start + col] > px[row_start + col + 1] else 0)
    return bits


def hamming_dist(a: int, b: int) -> int:
    return (a ^ b).bit_count()


def canonical_stem(img_path: Path) -> str:
    stem = img_path.stem.lower()
    # Strip Laeni-style leading class+index prefix (e.g. beau_lines_1012_, koilonychia_1007_)
    stem = re.sub(r"^(beau_lines|koilonychia|muehrckes_lines)_\d+_", "", stem)
    # Strip Roboflow augmentation suffix (_png_jpg.rf.<hash>, _jpg.rf.<hash>, .rf.<hash>)
    stem = re.sub(r"(_png|_jpg)?_jpg\.rf\.[0-9a-f]+$", "", stem)
    stem = re.sub(r"_png\.rf\.[0-9a-f]+$", "", stem)
    stem = re.sub(r"\.rf\.[0-9a-f]+$", "", stem)
    stem = re.sub(r"_aug\d+$", "", stem)
    return stem


def letterbox_square(img: Image.Image, size: int) -> Image.Image:
    w, h = img.size
    scale = size / max(1, max(w, h))
    new_w = max(1, min(size, int(round(w * scale))))
    new_h = max(1, min(size, int(round(h * scale))))
    resized = img.resize((new_w, new_h), Image.BILINEAR)
    canvas = Image.new("RGB", (size, size), (128, 128, 128))
    canvas.paste(resized, ((size - new_w) // 2, (size - new_h) // 2))
    return canvas


def center_crop_square(img: Image.Image, size: int) -> Image.Image:
    w, h = img.size
    side = min(w, h)
    left = (w - side) // 2
    top = (h - side) // 2
    return img.crop((left, top, left + side, top + side)).resize((size, size), Image.BILINEAR)


def crop_from_labelme_json(img: Image.Image, json_path: Path, margin_ratio: float = 0.12) -> Image.Image:
    if not json_path.exists():
        return img
    try:
        data = json.loads(json_path.read_text(encoding="utf-8"))
        xs, ys = [], []
        for shape in data.get("shapes", []):
            for pt in shape.get("points", []):
                if len(pt) >= 2:
                    xs.append(float(pt[0]))
                    ys.append(float(pt[1]))
        if not xs or not ys:
            return img
        w, h = img.size
        x0, x1 = max(0.0, min(xs)), min(float(w), max(xs))
        y0, y1 = max(0.0, min(ys)), min(float(h), max(ys))
        bw, bh = x1 - x0, y1 - y0
        if bw < 8 or bh < 8:
            return img
        pad_x = bw * margin_ratio
        pad_y = bh * margin_ratio
        crop_box = (
            int(max(0, x0 - pad_x)),
            int(max(0, y0 - pad_y)),
            int(min(w, x1 + pad_x)),
            int(min(h, y1 + pad_y)),
        )
        return img.crop(crop_box)
    except Exception:
        return img


def augment_image(img: Image.Image, rng: random.Random) -> Image.Image:
    if rng.random() < 0.5:
        img = img.transpose(Image.FLIP_LEFT_RIGHT)
    img = ImageEnhance.Brightness(img).enhance(rng.uniform(0.85, 1.15))
    img = ImageEnhance.Contrast(img).enhance(rng.uniform(0.85, 1.15))
    img = ImageEnhance.Color(img).enhance(rng.uniform(0.88, 1.12))
    angle = rng.uniform(-12.0, 12.0)
    img = img.rotate(angle, resample=Image.BILINEAR, expand=False, fillcolor=(128, 128, 128))
    return img


def normalize_label(raw_label: str, label_map: dict, preserve_raw: bool = False):
    key = raw_label.strip().lower()
    if not key:
        return None
    mapped = label_map.get(key)
    if mapped and mapped.upper() != "UNKNOWN":
        return raw_label.strip() if preserve_raw else mapped
    return None


def collect_labeled_images(source_dir: Path, label_map: dict, preserve_raw: bool = False):
    items = []
    images_dir = source_dir / "images"
    if not images_dir.exists():
        return items

    for csv_name in ("metadata.csv", "labels.csv"):
        csv_path = source_dir / csv_name
        if csv_path.exists():
            with open(csv_path, newline="", encoding="utf-8") as f:
                reader = csv.DictReader(f)
                for row in reader:
                    fname = (row.get("filename") or row.get("image") or "").strip()
                    raw_lbl = (row.get("label") or row.get("class") or "").strip()
                    unified = normalize_label(raw_lbl, label_map, preserve_raw=preserve_raw)
                    if not fname or not unified:
                        continue
                    candidate = images_dir / fname
                    if candidate.exists():
                        items.append((candidate, unified))
            if items:
                return items

    for subdir in sorted(images_dir.iterdir()):
        if not subdir.is_dir():
            continue
        unified = normalize_label(subdir.name, label_map, preserve_raw=preserve_raw)
        if not unified:
            print(f"[SKIP] Unmapped class subfolder: {subdir}")
            continue
        for img_file in sorted(subdir.iterdir()):
            if img_file.is_file() and img_file.suffix.lower() in IMAGE_EXTS:
                items.append((img_file, unified))
    return items


def group_near_duplicates(entries: list, max_hamming: int = 4, use_polygon_bbox: bool = False,
                          bbox_margin: float = 0.12, img_size: int = 224,
                          resize_mode: str = "letterbox") -> list:
    """Groups exact/near-duplicate images by stem, raw ROI dHash, AND final resized-image dHash."""
    n = len(entries)
    parent = list(range(n))

    def find(x):
        while parent[x] != x:
            parent[x] = parent[parent[x]]
            x = parent[x]
        return x

    def union(a, b):
        ra, rb = find(a), find(b)
        if ra != rb:
            parent[ra] = rb

    stem_owner = {}
    raw_hashes = []
    lb_hashes = []
    for i, (_, img_file, json_pair) in enumerate(entries):
        cs = canonical_stem(img_file)
        if cs in stem_owner:
            union(i, stem_owner[cs])
        else:
            stem_owner[cs] = i
        try:
            with Image.open(img_file) as im:
                rgb = im.convert("RGB")
                if use_polygon_bbox:
                    rgb = crop_from_labelme_json(rgb, json_pair, margin_ratio=bbox_margin)
                raw_hashes.append(compute_dhash(rgb))
                final_im = letterbox_square(rgb, img_size) if resize_mode == "letterbox" else center_crop_square(rgb, img_size)
                lb_hashes.append(compute_dhash(final_im))
        except Exception:
            raw_hashes.append(None)
            lb_hashes.append(None)

    valid_indices = [i for i in range(n) if raw_hashes[i] is not None or lb_hashes[i] is not None]
    for a_pos in range(len(valid_indices)):
        i = valid_indices[a_pos]
        rhi, lhi = raw_hashes[i], lb_hashes[i]
        for b_pos in range(a_pos + 1, len(valid_indices)):
            j = valid_indices[b_pos]
            if (rhi is not None and raw_hashes[j] is not None and hamming_dist(rhi, raw_hashes[j]) <= max_hamming) or \
               (lhi is not None and lb_hashes[j] is not None and hamming_dist(lhi, lb_hashes[j]) <= max_hamming):
                union(i, j)

    groups = defaultdict(list)
    for i in range(n):
        groups[find(i)].append(entries[i])
    return list(groups.values())


def unique_filename(source_name: str, img_file: Path, suffix: str = "") -> str:
    digest = hashlib.sha1(str(img_file).encode("utf-8")).hexdigest()[:8]
    return f"{source_name}_{digest}{suffix}_{img_file.stem}.jpg"


def main():
    parser = argparse.ArgumentParser(description="Preprocess nail disease datasets safely (no leakage)")
    parser.add_argument("--datasets", type=str, default="datasets")
    parser.add_argument("--output-dir", type=str, default="datasets/split")
    parser.add_argument("--csv-out", type=str, default="",
                        help="Optional output CSV path (defaults to <datasets>/all_nail_data.csv)")
    parser.add_argument("--label_map", type=str, default="app/src/main/assets/label_map.json")
    parser.add_argument("--img-size", type=int, default=224)
    parser.add_argument("--resize-mode", type=str, default="letterbox", choices=["letterbox", "center_crop"])
    parser.add_argument("--use-polygon-bbox", action="store_true", help="Crop ROI from paired LabelMe JSON if present")
    parser.add_argument("--bbox-margin", type=float, default=0.12)
    parser.add_argument("--dedup-hamming", type=int, default=4)
    parser.add_argument("--source-filter", type=str, default="",
                        help="Optional comma-separated dataset subfolder names to include (e.g. kattab_segmented)")
    parser.add_argument("--preserve-raw-labels", action="store_true")
    parser.add_argument("--keep-one-per-group", action="store_true",
                        help="Drop near-duplicate copies inside each cluster (recommended for Roboflow mirrors)")
    parser.add_argument("--aug-copies", type=int, default=0,
                        help="Optional offline train-only augmented copies (0 recommended; use online Keras aug)")
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()

    rng = random.Random(args.seed)
    project_root = Path(__file__).resolve().parent.parent
    root = Path(args.datasets) if Path(args.datasets).is_absolute() else (project_root / args.datasets)
    split_dir = Path(args.output_dir) if Path(args.output_dir).is_absolute() else (project_root / args.output_dir)
    label_map_path = Path(args.label_map) if Path(args.label_map).is_absolute() else (project_root / args.label_map)

    with open(label_map_path, encoding="utf-8") as f:
        raw_map = json.load(f)
    label_map = {k.strip().lower(): v for k, v in raw_map.items()}

    allowed_sources = {s.strip() for s in args.source_filter.split(",") if s.strip()} if args.source_filter else None
    by_label = defaultdict(list)
    for source in sorted(root.iterdir()):
        if not source.is_dir() or source.name in ("all_processed_data", "candidates") or source.name.startswith("split"):
            continue
        if allowed_sources is not None and source.name not in allowed_sources:
            continue
        found = collect_labeled_images(source, label_map, preserve_raw=args.preserve_raw_labels)
        if not found:
            print(f"[SKIP] {source.name}: no explicit per-image labels found.")
            continue
        for img_file, unified in found:
            json_pair = img_file.with_suffix(".json")
            by_label[unified].append((source.name, img_file, json_pair))

    if not by_label:
        print("[ERROR] No explicitly labeled images discovered across datasets.")
        return

    if split_dir.exists():
        shutil.rmtree(split_dir)

    csv_rows = []
    for label, entries in sorted(by_label.items()):
        groups = group_near_duplicates(
            entries,
            max_hamming=args.dedup_hamming,
            use_polygon_bbox=args.use_polygon_bbox,
            bbox_margin=args.bbox_margin,
            img_size=args.img_size,
            resize_mode=args.resize_mode,
        )
        rng.shuffle(groups)
        total_groups = len(groups)
        n_test = max(1, int(round(total_groups * 0.15))) if total_groups >= 7 else 0
        n_val = max(1, int(round(total_groups * 0.15))) if total_groups >= 5 else 0

        split_groups = (
            [("test", g) for g in groups[:n_test]]
            + [("validation", g) for g in groups[n_test:n_test + n_val]]
            + [("train", g) for g in groups[n_test + n_val:]]
        )
        print(f"Class {label:28s}: raw={len(entries):4d} | unique_groups={total_groups:4d} "
              f"(train_g={total_groups-n_test-n_val}, val_g={n_val}, test_g={n_test})")

        for split_name, grp in split_groups:
            chosen = [grp[0]] if (args.keep_one_per_group or split_name != "train") else grp
            for source_name, img_file, json_pair in chosen:
                out_dir = split_dir / split_name / label
                out_dir.mkdir(parents=True, exist_ok=True)
                try:
                    im = Image.open(img_file).convert("RGB")
                    if args.use_polygon_bbox:
                        im = crop_from_labelme_json(im, json_pair, margin_ratio=args.bbox_margin)
                    if args.resize_mode == "letterbox":
                        base_img = letterbox_square(im, args.img_size)
                    else:
                        base_img = center_crop_square(im, args.img_size)
                    orig_name = unique_filename(source_name, img_file)
                    out_path = out_dir / orig_name
                    base_img.save(out_path, quality=95)
                    rel_path = str(out_path.relative_to(root)) if str(out_path).startswith(str(root)) else str(out_path)
                    csv_rows.append([orig_name, label, split_name, rel_path])

                    if split_name == "train" and args.aug_copies > 0:
                        for k in range(args.aug_copies):
                            aug_img = augment_image(base_img, rng)
                            aug_name = unique_filename(source_name, img_file, suffix=f"_aug{k}")
                            aug_path = out_dir / aug_name
                            aug_img.save(aug_path, quality=95)
                            aug_rel = str(aug_path.relative_to(root)) if str(aug_path).startswith(str(root)) else str(aug_path)
                            csv_rows.append([aug_name, label, split_name, aug_rel])
                except Exception as e:
                    print(f"[WARN] Failed {img_file}: {e}")

    merged_csv = (
        (Path(args.csv_out) if Path(args.csv_out).is_absolute() else (project_root / args.csv_out))
        if args.csv_out
        else (root / "all_nail_data.csv")
    )
    merged_csv.parent.mkdir(parents=True, exist_ok=True)
    with open(merged_csv, "w", newline="", encoding="utf-8") as f:
        writer = csv.writer(f)
        writer.writerow(["filename", "label", "split", "path"])
        writer.writerows(csv_rows)

    print(f"[+] Wrote {len(csv_rows)} preprocessed entries to {merged_csv} across {len(by_label)} classes (resize={args.resize_mode}, size={args.img_size}).")


if __name__ == "__main__":
    main()
