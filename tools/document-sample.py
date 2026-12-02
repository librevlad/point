"""Public synthetic input; no personal data or prefilled recognition result."""
from pathlib import Path
import subprocess
from PIL import Image, ImageDraw, ImageFont
import csv
import io

out = Path("build/document-sample").resolve()
out.mkdir(parents=True, exist_ok=True)
im = Image.new("RGB", (1200, 820), (246, 244, 236))
draw = ImageDraw.Draw(im)
font = ImageFont.truetype("/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf", 34)
bold = ImageFont.truetype("/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf", 34)
draw.text((340, 58), "АКТ (ТЕСТОВИЙ ЗРАЗОК)", font=bold, fill=(25,25,25))
draw.text((65, 125), "Відомість обліку майна", font=font, fill=(25,25,25))
rows = [("№", "Найменування", "Од.", "Кількість"), ("1", "Папір А4", "пач.", "12"), ("2", "Ручка", "шт.", "30"), ("3", "Папка", "шт.", "8"), ("4", "Олівець", "шт.", "15")]
xs = [60, 150, 660, 850, 1140]
top = 215
rh = 84
for x in xs:
    draw.line((x,top,x,top+rh*len(rows)), fill=(30,30,30), width=3)
for i,row in enumerate(rows):
    y = top+i*rh
    draw.line((xs[0],y,xs[-1],y), fill=(30,30,30), width=3)
    for c, value in enumerate(row):
        draw.text((xs[c]+15,y+22), value, font=font, fill=(25,25,25))
draw.line((xs[0],top+rh*len(rows),xs[-1],top+rh*len(rows)), fill=(30,30,30), width=3)
draw.text((65, 690), "Примітка: навчальний приклад", font=font, fill=(20,20,20))
draw.text((65, 750), "Без підпису та печатки", font=font, fill=(20,20,20))
im.save(out / "original.png")
# OCR the actual input pixels, not the string fixtures. Table bounds are known in this
# controlled writer integration test; this is not the production vision/AI path.
recognized = []
for r in range(len(rows)):
    line = []
    for c in range(len(xs)-1):
        cut = im.crop((xs[c]+5,top+r*rh+5,xs[c+1]-5,top+(r+1)*rh-5))
        buf = io.BytesIO()
        cut.save(buf, format="PNG")
        result = subprocess.run(["tesseract","stdin","stdout","-l","ukr+eng","--psm","7"],input=buf.getvalue(),capture_output=True,check=True)
        line.append(" ".join(result.stdout.decode().split()))
    recognized.append(line)
with (out / "ocr.tsv").open("w",encoding="utf-8",newline="") as stream:
    csv.writer(stream,delimiter="\t",lineterminator="\n").writerows(recognized)
print((out / "ocr.tsv").read_text())
