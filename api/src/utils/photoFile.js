const MAX_PHOTO_BYTES = 5 * 1024 * 1024;
const PNG_SIGNATURE = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
const JPEG_FRAME_MARKERS = new Set([0xc0, 0xc1, 0xc2, 0xc3, 0xc5, 0xc6, 0xc7, 0xc9, 0xca, 0xcb, 0xcd, 0xce, 0xcf]);

function isPng(photo) {
  if (!photo.subarray(0, 8).equals(PNG_SIGNATURE) || photo.length < 45 ||
      photo.readUInt32BE(8) !== 13 || photo.toString('latin1', 12, 16) !== 'IHDR' ||
      photo.readUInt32BE(16) === 0 || photo.readUInt32BE(20) === 0) return false;

  let hasImageData = false;
  for (let offset = 33; offset + 12 <= photo.length;) {
    const size = photo.readUInt32BE(offset);
    const type = photo.toString('latin1', offset + 4, offset + 8);
    offset += size + 12;
    if (offset > photo.length) return false;
    if (type === 'IDAT' && size > 0) hasImageData = true;
    if (type === 'IEND') return hasImageData && size === 0 && offset === photo.length;
  }
  return false;
}

function isJpeg(photo) {
  if (photo.length < 4 || photo.readUInt16BE(0) !== 0xffd8 ||
      photo.readUInt16BE(photo.length - 2) !== 0xffd9) return false;

  let hasFrame = false;
  const imageEnd = photo.length - 2;
  for (let offset = 2; offset < imageEnd;) {
    if (photo[offset++] !== 0xff) return false;
    while (photo[offset] === 0xff) offset++;
    const marker = photo[offset++];
    if (offset + 2 > imageEnd) return false;
    const size = photo.readUInt16BE(offset);
    if (size < 2 || offset + size > imageEnd) return false;
    if (JPEG_FRAME_MARKERS.has(marker)) {
      if (size < 11 || photo.readUInt16BE(offset + 3) === 0 ||
          photo.readUInt16BE(offset + 5) === 0) return false;
      hasFrame = true;
    }
    if (marker === 0xda) return hasFrame && size >= 8 && offset + size < imageEnd;
    offset += size;
  }
  return false;
}

function isWebp(photo) {
  if (photo.length < 20 || photo.toString('latin1', 0, 4) !== 'RIFF' ||
      photo.toString('latin1', 8, 12) !== 'WEBP' ||
      photo.readUInt32LE(4) !== photo.length - 8) return false;

  return hasWebpFrame(photo, 12, photo.length, true);
}

function hasWebpFrame(photo, start, end, isContainer) {
  let hasFrame = false;
  let isExtended = false;
  for (let offset = start; offset < end;) {
    if (offset + 8 > end) return false;
    const type = photo.toString('latin1', offset, offset + 4);
    const size = photo.readUInt32LE(offset + 4);
    const data = offset + 8;
    const next = data + size + size % 2;
    if (next > end) return false;

    if (type === 'VP8X') {
      if (!isContainer || offset !== start || size !== 10) return false;
      isExtended = true;
    } else if (type === 'VP8 ') {
      if (size <= 10 || photo[data] % 2 !== 0 ||
          photo.readUIntBE(data + 3, 3) !== 0x9d012a) return false;
      hasFrame = true;
    } else if (type === 'VP8L') {
      if (size <= 5 || photo[data] !== 0x2f) return false;
      hasFrame = true;
    } else if (type === 'ANMF') {
      // Frame data follows the 16-byte header and must contain its own bitstream chunk.
      if (!isExtended || !hasWebpFrame(photo, data + 16, data + size, false)) return false;
      hasFrame = true;
    } else if (isContainer && offset === start) {
      return false;
    }
    offset = next;
  }
  return hasFrame;
}

// Check signatures and basic container structure without decoding image pixels.
function detectPhotoMimeType(photo) {
  if (isJpeg(photo)) return 'image/jpeg';
  if (isPng(photo)) return 'image/png';
  if (isWebp(photo)) return 'image/webp';
  return null;
}

module.exports = { MAX_PHOTO_BYTES, detectPhotoMimeType };
