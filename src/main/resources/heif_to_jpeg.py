"""Read a single FACNO attachment on stdin and write only the primary image on stdout."""
import io
import resource
import sys

if sys.platform == "linux":
    resource.setrlimit(resource.RLIMIT_AS, (1024 ** 3, 1024 ** 3))
resource.setrlimit(resource.RLIMIT_CPU, (12, 12))

from PIL import Image
from pillow_heif import open_heif, options

options.DECODE_THREADS = 2
options.THUMBNAILS = False
options.DEPTH_IMAGES = False
options.AUX_IMAGES = False
limit = 5 * 1024 * 1024
source = sys.stdin.buffer.read(limit + 1)
if not 0 < len(source) <= limit:
    sys.exit(1)

# libheif applies the container's rotation and mirroring when decoding.
container = open_heif(source, convert_hdr_to_8bit=True)
width, height = container.size
if not (0 < width <= 16384 and 0 < height <= 16384 and width * height <= 50_000_000):
    sys.exit(1)
image = container.to_pillow()
del container, source
image.thumbnail((4096, 4096), Image.Resampling.LANCZOS)
if image.mode != "RGB":
    image = image.convert("RGB")
image.info.clear()
for quality in (92, 84, 74):
    output = io.BytesIO()
    image.save(output, format="JPEG", quality=quality)
    if output.tell() <= limit:
        sys.stdout.buffer.write(output.getbuffer())
        sys.exit(0)
sys.exit(1)
