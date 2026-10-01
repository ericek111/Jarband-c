// The waterfall is a ring of rows in one texture, drawn by a single fragment shader. Each row keeps
// the span it was measured over, so zooming and panning only change a uniform: old rows are
// redrawn at once at their own resolution, and new rows arrive sharp for the new view.

export const TEXTURE_WIDTH = 4096;
const VERTEX = `#version 300 es
void main() {
  // One triangle that covers the screen.
  vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
  gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}`;

const FRAGMENT = `#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D rows;
uniform sampler2D meta;
uniform sampler2D palette;
uniform int head;
uniform int rowCount;
uniform int texRows;
uniform vec2 size;
uniform vec2 view;
uniform vec2 levels;
uniform vec2 db;
out vec4 color;

const vec4 background = vec4(0.02, 0.02, 0.06, 1.0);

void main() {
  int age = int(size.y - gl_FragCoord.y);
  if (age >= rowCount) { color = background; return; }
  int row = (head - age + texRows) % texRows;
  vec4 m = texelFetch(meta, ivec2(0, row), 0);
  if (m.w == 0.0) { color = background; return; }

  float x0 = floor(gl_FragCoord.x) / size.x;
  float x1 = (floor(gl_FragCoord.x) + 1.0) / size.x;
  float f0 = mix(view.x, view.y, x0);
  float f1 = mix(view.x, view.y, x1);
  float u0 = (f0 - m.x) / (m.y - m.x);
  float u1 = (f1 - m.x) / (m.y - m.x);
  if (u1 <= 0.0 || u0 >= 1.0) { color = background; return; }

  // A row measured wider than the screen shows now has several bins per pixel: take the loudest,
  // as the server does, so a narrow carrier survives zooming out.
  int bins = int(m.z);
  int c0 = clamp(int(floor(u0 * m.z)), 0, bins - 1);
  int c1 = clamp(int(ceil(u1 * m.z)) - 1, c0, bins - 1);
  int step = max(1, (c1 - c0 + 31) / 32);
  float v = 0.0;
  for (int c = c0; c <= c1; c += step) {
    v = max(v, texelFetch(rows, ivec2(c, row), 0).r);
  }
  float level = db.x + v * 255.0 * db.y;
  float t = clamp((level - levels.x) / (levels.y - levels.x), 0.0, 1.0);
  color = texture(palette, vec2(t, 0.5));
}`;

// The Swing debug waterfall's "classic" palette.
const CLASSIC = [
  0x000020, 0x000030, 0x000050, 0x000091, 0x1e90ff, 0xffffff, 0xffff00, 0xfe6d16,
  0xfe6d16, 0xff0000, 0xff0000, 0xc60000, 0x9f0000, 0x750000, 0x4a0000
];

export function paletteRgb(t: number): [number, number, number] {
  const x = Math.min(Math.max(t, 0), 1) * (CLASSIC.length - 1);
  const i = Math.min(Math.floor(x), CLASSIC.length - 2);
  const r = x - i;
  const a = CLASSIC[i];
  const b = CLASSIC[i + 1];
  const mix = (shift: number) => Math.round(((a >> shift) & 255) * (1 - r) + ((b >> shift) & 255) * r);
  return [mix(16), mix(8), mix(0)];
}

export class WaterfallGl {
  private readonly gl: WebGL2RenderingContext;
  private readonly program: WebGLProgram;
  private readonly rowsTex: WebGLTexture;
  private readonly metaTex: WebGLTexture;
  private readonly paletteTex: WebGLTexture;
  private readonly uniforms: Record<string, WebGLUniformLocation | null> = {};
  readonly texRows: number;
  private head = -1;
  private rowCount = 0;
  private readonly metaRow = new Float32Array(4);

  constructor(private readonly canvas: HTMLCanvasElement, texRows = 2048) {
    const gl = canvas.getContext('webgl2', { antialias: false, alpha: false, preserveDrawingBuffer: false });
    if (!gl) throw new Error('This browser has no WebGL2');
    this.gl = gl;
    this.texRows = Math.min(texRows, gl.getParameter(gl.MAX_TEXTURE_SIZE));
    this.program = link(gl, VERTEX, FRAGMENT);
    for (const name of ['rows', 'meta', 'palette', 'head', 'rowCount', 'texRows', 'size', 'view', 'levels', 'db']) {
      this.uniforms[name] = gl.getUniformLocation(this.program, name);
    }
    gl.pixelStorei(gl.UNPACK_ALIGNMENT, 1);

    this.rowsTex = texture(gl);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.R8, TEXTURE_WIDTH, this.texRows, 0, gl.RED, gl.UNSIGNED_BYTE, null);
    this.metaTex = texture(gl);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA32F, 1, this.texRows, 0, gl.RGBA, gl.FLOAT,
      new Float32Array(4 * this.texRows));

    const colors = new Uint8Array(256 * 4);
    for (let i = 0; i < 256; i++) {
      const [r, g, b] = paletteRgb(i / 255);
      colors.set([r, g, b, 255], i * 4);
    }
    this.paletteTex = texture(gl, gl.LINEAR);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA8, 256, 1, 0, gl.RGBA, gl.UNSIGNED_BYTE, colors);
  }

  /** Drops every row, for when the source changes. */
  clear() {
    const gl = this.gl;
    gl.bindTexture(gl.TEXTURE_2D, this.metaTex);
    gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, 0, 1, this.texRows, gl.RGBA, gl.FLOAT, new Float32Array(4 * this.texRows));
    this.head = -1;
    this.rowCount = 0;
  }

  /** startHz and endHz are relative to a fixed reference, to stay precise in 32-bit floats. */
  push(levels: Uint8Array, startHz: number, endHz: number) {
    const gl = this.gl;
    const bins = Math.min(levels.length, TEXTURE_WIDTH);
    this.head = (this.head + 1) % this.texRows;
    this.rowCount = Math.min(this.rowCount + 1, this.texRows);
    gl.bindTexture(gl.TEXTURE_2D, this.rowsTex);
    gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, this.head, bins, 1, gl.RED, gl.UNSIGNED_BYTE, levels, 0);
    this.metaRow[0] = startHz;
    this.metaRow[1] = endHz;
    this.metaRow[2] = bins;
    this.metaRow[3] = 1;
    gl.bindTexture(gl.TEXTURE_2D, this.metaTex);
    gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, this.head, 1, 1, gl.RGBA, gl.FLOAT, this.metaRow);
  }

  draw(viewStartHz: number, viewEndHz: number, minDb: number, maxDb: number, dbOffset: number, dbStep: number) {
    const gl = this.gl;
    const width = this.canvas.width;
    const height = this.canvas.height;
    gl.viewport(0, 0, width, height);
    gl.useProgram(this.program);
    bindUnit(gl, 0, this.rowsTex);
    bindUnit(gl, 1, this.metaTex);
    bindUnit(gl, 2, this.paletteTex);
    const u = this.uniforms;
    gl.uniform1i(u.rows, 0);
    gl.uniform1i(u.meta, 1);
    gl.uniform1i(u.palette, 2);
    gl.uniform1i(u.head, Math.max(this.head, 0));
    gl.uniform1i(u.rowCount, this.rowCount);
    gl.uniform1i(u.texRows, this.texRows);
    gl.uniform2f(u.size, width, height);
    gl.uniform2f(u.view, viewStartHz, viewEndHz);
    gl.uniform2f(u.levels, minDb, Math.max(maxDb, minDb + 0.1));
    gl.uniform2f(u.db, dbOffset, dbStep);
    gl.drawArrays(gl.TRIANGLES, 0, 3);
  }
}

function texture(gl: WebGL2RenderingContext, filter: number = gl.NEAREST): WebGLTexture {
  const tex = gl.createTexture()!;
  gl.bindTexture(gl.TEXTURE_2D, tex);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, filter);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, filter);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
  return tex;
}

function bindUnit(gl: WebGL2RenderingContext, unit: number, tex: WebGLTexture) {
  gl.activeTexture(gl.TEXTURE0 + unit);
  gl.bindTexture(gl.TEXTURE_2D, tex);
}

function link(gl: WebGL2RenderingContext, vertex: string, fragment: string): WebGLProgram {
  const program = gl.createProgram()!;
  for (const [type, source] of [[gl.VERTEX_SHADER, vertex], [gl.FRAGMENT_SHADER, fragment]] as const) {
    const shader = gl.createShader(type)!;
    gl.shaderSource(shader, source);
    gl.compileShader(shader);
    if (!gl.getShaderParameter(shader, gl.COMPILE_STATUS)) {
      throw new Error(`Shader: ${gl.getShaderInfoLog(shader)}`);
    }
    gl.attachShader(program, shader);
  }
  gl.linkProgram(program);
  if (!gl.getProgramParameter(program, gl.LINK_STATUS)) {
    throw new Error(`Program: ${gl.getProgramInfoLog(program)}`);
  }
  return program;
}
