/** Opus timestamps in Ogg are always counted at 48 kHz, whatever rate the audio was coded at. */
export const OGG_OPUS_GRANULE_RATE = 48_000;

const PAGE_BODY_BYTES = 4096;
const CRC_TABLE = crcTable();

/**
 * Writes a mono Ogg Opus file from whole Opus packets, in memory.
 * Each packet ends on the page it starts on, so every page's granule position is its last packet's.
 */
export class OggOpusWriter {
  private readonly parts: Uint8Array<ArrayBuffer>[] = [];
  private readonly serial = Math.floor(Math.random() * 0x1_0000_0000);
  private pageSequence = 0;
  private pagePackets: Uint8Array[] = [];
  private pageBytes = 0;
  private pageGranule = 0;

  constructor(inputSampleRate: number, preSkip: number, comments: string[]) {
    this.writePage([opusHead(inputSampleRate, preSkip)], 0, 0x02);
    this.writePage([opusTags(comments)], 0, 0);
  }

  /** Adds a packet; `granule` is the 48 kHz sample count up to the end of it. */
  addPacket(packet: Uint8Array, granule: number) {
    const segments = this.pagePackets.reduce((sum, item) => sum + lacingLength(item), 0);
    if (this.pagePackets.length
        && (segments + lacingLength(packet) > 255 || this.pageBytes + packet.length > PAGE_BODY_BYTES)) {
      this.writePage(this.pagePackets, this.pageGranule, 0);
      this.pagePackets = [];
      this.pageBytes = 0;
    }
    this.pagePackets.push(packet);
    this.pageBytes += packet.length;
    this.pageGranule = granule;
  }

  /**
   * Ends the stream. A `finalGranule` below the last packet's trims the padding
   * off the end of the last packet, so the file lasts exactly as long as asked.
   */
  finish(finalGranule: number) {
    if (!this.pagePackets.length) throw new Error('An Ogg Opus file needs at least one audio packet.');
    this.writePage(this.pagePackets, Math.min(this.pageGranule, finalGranule), 0x04);
    this.pagePackets = [];
    return this.parts;
  }

  private writePage(packets: Uint8Array[], granule: number, headerType: number) {
    const lacing: number[] = [];
    let bodyBytes = 0;
    for (const packet of packets) {
      for (let left = packet.length; ; left -= 255) {
        lacing.push(Math.min(left, 255));
        if (left < 255) break;
      }
      bodyBytes += packet.length;
    }
    const page = new Uint8Array(27 + lacing.length + bodyBytes);
    const view = new DataView(page.buffer);
    page.set([0x4f, 0x67, 0x67, 0x53], 0);
    page[5] = headerType;
    view.setBigUint64(6, BigInt(granule), true);
    view.setUint32(14, this.serial, true);
    view.setUint32(18, this.pageSequence++, true);
    page[26] = lacing.length;
    page.set(lacing, 27);
    let offset = 27 + lacing.length;
    for (const packet of packets) {
      page.set(packet, offset);
      offset += packet.length;
    }
    view.setUint32(22, oggCrc(page), true);
    this.parts.push(page);
  }
}

/**
 * An Opus packet of digital silence lasting `frameMillis`, made of CELT frames that
 * carry only the silence flag. Opus allows 2.5, 5, 10 and 20 ms frames, and
 * packets of up to six 20 ms frames.
 */
export function opusSilencePacket(frameMillis: number) {
  const single = [2.5, 5, 10, 20].indexOf(frameMillis);
  if (single >= 0) return new Uint8Array([(28 + single) << 3, 0xff, 0xfe]);
  const frames = frameMillis / 20;
  if (!Number.isInteger(frames) || frames < 2 || frames > 6) {
    throw new Error(`Opus has no ${frameMillis} ms packet.`);
  }
  // Code 3: a count of equally long frames follows the TOC byte.
  const packet = new Uint8Array(2 + frames * 2);
  packet[0] = (31 << 3) | 3;
  packet[1] = frames;
  for (let i = 0; i < frames; i++) packet.set([0xff, 0xfe], 2 + i * 2);
  return packet;
}

function lacingLength(packet: Uint8Array) {
  return Math.floor(packet.length / 255) + 1;
}

function opusHead(inputSampleRate: number, preSkip: number) {
  const head = new Uint8Array(19);
  const view = new DataView(head.buffer);
  head.set(new TextEncoder().encode('OpusHead'), 0);
  head[8] = 1;
  head[9] = 1;
  view.setUint16(10, preSkip, true);
  view.setUint32(12, inputSampleRate, true);
  return head;
}

function opusTags(comments: string[]) {
  const encoder = new TextEncoder();
  const vendor = encoder.encode('Jarband');
  const encoded = comments.map(comment => encoder.encode(comment));
  const tags = new Uint8Array(8 + 4 + vendor.length + 4
    + encoded.reduce((sum, comment) => sum + 4 + comment.length, 0));
  const view = new DataView(tags.buffer);
  tags.set(encoder.encode('OpusTags'), 0);
  view.setUint32(8, vendor.length, true);
  tags.set(vendor, 12);
  let offset = 12 + vendor.length;
  view.setUint32(offset, encoded.length, true);
  offset += 4;
  for (const comment of encoded) {
    view.setUint32(offset, comment.length, true);
    tags.set(comment, offset + 4);
    offset += 4 + comment.length;
  }
  return tags;
}

function oggCrc(bytes: Uint8Array) {
  let crc = 0;
  for (const byte of bytes) {
    crc = ((crc << 8) ^ CRC_TABLE[((crc >>> 24) ^ byte) & 0xff]) >>> 0;
  }
  return crc;
}

function crcTable() {
  const table = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    let r = i << 24;
    for (let bit = 0; bit < 8; bit++) {
      r = r & 0x80000000 ? (r << 1) ^ 0x04c11db7 : r << 1;
    }
    table[i] = r >>> 0;
  }
  return table;
}
