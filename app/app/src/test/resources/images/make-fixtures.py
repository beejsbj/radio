"""Writes the small test pictures that carry a location marker, for ImageScrubberTest.

Every picture here is made from nothing by this script (Pillow), so there is no third-party image in the
repository. Each holds the text GPS-MARKER-51.5N in the metadata its format has, which the test looks for
in what Radio would send. Run: python3 make-fixtures.py (needs Pillow).
"""
from PIL import Image, PngImagePlugin

MARKER = "GPS-MARKER-51.5N"
here = __file__.rsplit("/", 1)[0]


def exif_with_marker(orientation=1):
    exif = Image.Exif()
    exif[0x010E] = MARKER          # ImageDescription
    exif[0x0112] = orientation     # Orientation
    gps = exif.get_ifd(0x8825)     # GPS IFD
    gps[1] = "N"
    gps[2] = (51.0, 30.0, 0.0)
    return exif


# 64 wide, 48 high, stored sideways: upright it is 48 wide and 64 high.
photo = Image.new("RGB", (64, 48), (200, 120, 40))
photo.save(f"{here}/photo-gps.jpg", "JPEG", exif=exif_with_marker(orientation=6))
photo.save(f"{here}/photo-gps.webp", "WEBP", exif=exif_with_marker())

info = PngImagePlugin.PngInfo()
info.add_text("Location", MARKER)
photo.save(f"{here}/photo-gps.png", "PNG", pnginfo=info, exif=exif_with_marker())

sticker = Image.new("RGBA", (32, 32), (10, 200, 10, 255))
for x in range(8):
    for y in range(8):
        sticker.putpixel((x, y), (0, 0, 0, 0))
sticker.save(f"{here}/sticker-gps.png", "PNG", pnginfo=info)

frames = [Image.new("RGB", (16, 16), colour) for colour in ((255, 0, 0), (0, 0, 255))]
frames[0].save(f"{here}/animated-gps.gif", "GIF", save_all=True, append_images=frames[1:], duration=100, loop=0, comment=MARKER)
