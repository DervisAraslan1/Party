"""Kullanıcının verdiği simge görselinden (branding/party_icon_source.jpg) uygulama ve web simgelerini üretir.
Çalıştır: python branding/make_icons.py"""
from pathlib import Path
from PIL import Image, ImageDraw, ImageFilter
import numpy as np

root = Path(__file__).resolve().parent.parent
src = Image.open(root / "branding/party_icon_source.jpg").convert("RGB")
a = np.asarray(src).astype(int)

# Simgenin yuvarlatılmış karesi: beyaz zemin dışındaki koyu bölge
L, T, R, B = 200, 201, 824, 824
radius = 127  # kaynak görselde ölçüldü (yay denkleminden, 4 farklı derinlikte 126-128)

# --- Web: köşeleri şeffaf, 512 px ---
sq = src.crop((L, T, R, B)).resize((512, 512), Image.LANCZOS)
scale = 512 / (R - L)
mask = Image.new("L", (512 * 4, 512 * 4), 0)
ImageDraw.Draw(mask).rounded_rectangle((0, 0, 512 * 4 - 1, 512 * 4 - 1), radius=int(radius * scale * 4), fill=255)
mask = mask.resize((512, 512), Image.LANCZOS)
web = sq.copy(); web.putalpha(mask)
out = root / "server/public"
web.save(out / "icon.png")
web.resize((192, 192), Image.LANCZOS).save(out / "icon-192.png")
web.resize((48, 48), Image.LANCZOS).save(out / "favicon.png")

# --- Android adaptive icon (108dp tuval, xxxhdpi 432 px) ---
# Köşelerden içeri alınmış tam dolu kare; kenarlar dışa doğru uzatılıp bulanıklaştırılır, maske nereyi keserse kessin dolu görünür.
inset = int(radius * 0.32)
art = src.crop((L + inset, T + inset, R - inset, B - inset))
N, A = 432, 296  # tuval, sanat (≈74dp: görünür alan 72dp, kompozisyon bütün kalır)
art = art.resize((A, A), Image.LANCZOS)
pad = (N - A) // 2
arr = np.pad(np.asarray(art), ((pad, N - A - pad), (pad, N - A - pad), (0, 0)), mode="edge")
canvas = Image.fromarray(arr).filter(ImageFilter.GaussianBlur(14))
canvas.paste(art, (pad, pad))
# Sanatın kenarını yumuşak geçişle birleştir
edge = Image.new("L", (N, N), 0)
ImageDraw.Draw(edge).rectangle((pad + 10, pad + 10, pad + A - 11, pad + A - 11), fill=255)
edge = edge.filter(ImageFilter.GaussianBlur(8))
blurred = Image.fromarray(arr).filter(ImageFilter.GaussianBlur(14))
full = Image.composite(canvas, blurred, edge)
res = root / "app/src/main/res"
(res / "drawable-nodpi").mkdir(parents=True, exist_ok=True)
full.save(res / "drawable-nodpi/ic_launcher_art.png")

# Önizleme: daire ve yuvarlak kare maskeli
prev = Image.new("RGB", (N * 2 + 60, N + 40), (233, 230, 239))
for i, kind in enumerate(["circle", "squircle"]):
    m = Image.new("L", (N, N), 0); d = ImageDraw.Draw(m)
    vis = int(N * 72 / 108); o = (N - vis) // 2
    view = full.crop((o, o, o + vis, o + vis)).resize((N, N), Image.LANCZOS)
    if kind == "circle": d.ellipse((0, 0, N - 1, N - 1), fill=255)
    else: d.rounded_rectangle((0, 0, N - 1, N - 1), radius=N // 4, fill=255)
    prev.paste(view, (20 + i * (N + 20), 20), m)
prev.save(root / "branding/launcher_preview.png")
print("tamam")
