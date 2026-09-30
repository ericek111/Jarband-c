export type ZipEntry = {
  name: string;
  parts: Uint8Array<ArrayBuffer>[];
};

const CRC_TABLE = crcTable();

/** An uncompressed zip. Its entries are Opus files already, which would not shrink any further. */
export function zipStored(entries: ZipEntry[], modified: Date) {
  const encoder = new TextEncoder();
  const time = (modified.getHours() << 11) | (modified.getMinutes() << 5) | (modified.getSeconds() >> 1);
  const date = ((modified.getFullYear() - 1980) << 9) | ((modified.getMonth() + 1) << 5) | modified.getDate();
  const parts: Uint8Array<ArrayBuffer>[] = [];
  const central: Uint8Array<ArrayBuffer>[] = [];
  let offset = 0;

  for (const entry of entries) {
    const name = encoder.encode(entry.name);
    const size = entry.parts.reduce((sum, part) => sum + part.length, 0);
    let crc = 0xffffffff;
    for (const part of entry.parts) crc = crc32Update(crc, part);
    crc = (crc ^ 0xffffffff) >>> 0;

    const local = new Uint8Array(30 + name.length);
    const localView = new DataView(local.buffer);
    localView.setUint32(0, 0x04034b50, true);
    writeCommon(localView, 4, time, date, crc, size);
    localView.setUint16(26, name.length, true);
    local.set(name, 30);

    const record = new Uint8Array(46 + name.length);
    const recordView = new DataView(record.buffer);
    recordView.setUint32(0, 0x02014b50, true);
    recordView.setUint16(4, 20, true);
    writeCommon(recordView, 6, time, date, crc, size);
    recordView.setUint16(28, name.length, true);
    recordView.setUint32(42, offset, true);
    record.set(name, 46);

    parts.push(local, ...entry.parts);
    central.push(record);
    offset += local.length + size;
  }

  const centralBytes = central.reduce((sum, record) => sum + record.length, 0);
  const end = new Uint8Array(22);
  const endView = new DataView(end.buffer);
  endView.setUint32(0, 0x06054b50, true);
  endView.setUint16(8, entries.length, true);
  endView.setUint16(10, entries.length, true);
  endView.setUint32(12, centralBytes, true);
  endView.setUint32(16, offset, true);
  return new Blob([...parts, ...central, end], { type: 'application/zip' });
}

/** The fields a local header and a central directory record share, from "version needed" on. */
function writeCommon(view: DataView, at: number, time: number, date: number, crc: number, size: number) {
  view.setUint16(at, 20, true);
  view.setUint16(at + 2, 0x0800, true); // names are UTF-8
  view.setUint16(at + 4, 0, true); // stored
  view.setUint16(at + 6, time, true);
  view.setUint16(at + 8, date, true);
  view.setUint32(at + 10, crc, true);
  view.setUint32(at + 14, size, true);
  view.setUint32(at + 18, size, true);
}

function crc32Update(crc: number, bytes: Uint8Array) {
  for (const byte of bytes) {
    crc = CRC_TABLE[(crc ^ byte) & 0xff] ^ (crc >>> 8);
  }
  return crc;
}

function crcTable() {
  const table = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    let r = i;
    for (let bit = 0; bit < 8; bit++) {
      r = r & 1 ? (r >>> 1) ^ 0xedb88320 : r >>> 1;
    }
    table[i] = r >>> 0;
  }
  return table;
}
