// SPDX-License-Identifier: GPL-3.0-or-later
//! The Linktou mark (`assets/brand/linktou-icon.svg`): two dots, one for the
//! phone and one for the PC, joined by one bold burnt-orange rainbow arc
//! above them, the arc ends meeting the dots, on a cream tile. Drawn in code
//! at any pixel size: the tray, window and toast icons at runtime, and the
//! executable's icon at build time (`build.rs` includes this file), so every
//! size is sharp without bitmap assets. At 32 px and below the strokes are
//! heavier and the tile fills more of the square, as in the hand-tuned small
//! sizes. The upstream NectarLink mark (the Waggle Dance) is kept only in
//! `assets/brand/icon.svg` for upstream reference; this file draws Linktou.

// Cream tile, its orange rim, the ink dots and the orange arc
// (docs/design/tokens.json, Linktou palette).
const TILE: [f32; 3] = rgb(0xFA, 0xF8, 0xF3);
const RIM: [f32; 3] = rgb(0xE6, 0x5C, 0x00);
const INK: [f32; 3] = rgb(0x1F, 0x1E, 0x1B);
const ORANGE: [f32; 3] = rgb(0xE6, 0x5C, 0x00);

/// The arc in a 100x100 design grid: the upper half of an ellipse centred
/// at (50, 68.4), from the left dot to the right dot. The dots sit at the
/// arc's ends, so the arc meets them.
const ARC_CENTER: (f32, f32) = (50.0, 68.4);
const ARC_RX: f32 = 30.3;
const ARC_RY: f32 = 39.5;
const DOT_LEFT: (f32, f32) = (19.7, 68.4);
const DOT_RIGHT: (f32, f32) = (80.3, 68.4);

/// Supersampling grid per pixel (SS×SS samples) for smooth edges.
const SS: usize = 4;

const fn rgb(r: u8, g: u8, b: u8) -> [f32; 3] {
    [r as f32, g as f32, b as f32]
}

/// Sizes in the design grid: the small sizes are drawn bolder.
struct Geometry {
    inset: f32,
    corner: f32,
    stroke: f32,
    dot: f32,
}

impl Geometry {
    fn for_size(size: usize) -> Self {
        if size <= 32 {
            Geometry { inset: 2.0, corner: 20.0, stroke: 11.4, dot: 9.8 }
        } else {
            Geometry { inset: 4.0, corner: 22.0, stroke: 10.4, dot: 9.2 }
        }
    }
}

/// The arc as a polyline: the upper half of its ellipse, 64 segments.
fn arc_points() -> Vec<(f32, f32)> {
    const STEPS: usize = 64;
    (0..=STEPS)
        .map(|step| {
            let t = std::f32::consts::PI + step as f32 / STEPS as f32 * std::f32::consts::PI;
            (ARC_CENTER.0 + ARC_RX * t.cos(), ARC_CENTER.1 + ARC_RY * t.sin())
        })
        .collect()
}

/// Renders the mark as straight-alpha RGBA, row by row, `size`×`size`.
pub fn render(size: usize) -> Vec<u8> {
    let g = Geometry::for_size(size);
    let unit = 100.0 / size as f32;
    let arc = Stroke::new(&arc_points());
    // The rim is at least about a pixel wide, so the tile keeps an edge on dark taskbars.
    let rim = (1.5f32).max(unit * 0.6);

    let mut out = vec![0u8; size * size * 4];
    for py in 0..size {
        for px in 0..size {
            let mut color = [0f32; 3];
            let mut covered = 0usize;
            for sy in 0..SS {
                for sx in 0..SS {
                    // The sample in the design grid.
                    let x = (px as f32 + (sx as f32 + 0.5) / SS as f32) * unit;
                    let y = (py as f32 + (sy as f32 + 0.5) / SS as f32) * unit;
                    let edge = rounded_square_distance(x, y, g.inset, g.corner);
                    if edge > 0.0 {
                        continue;
                    }
                    covered += 1;
                    let half = g.stroke / 2.0;
                    let in_dot = |c: (f32, f32)| (x - c.0).powi(2) + (y - c.1).powi(2) <= g.dot * g.dot;
                    let paint = if in_dot(DOT_LEFT) || in_dot(DOT_RIGHT) {
                        INK
                    } else if arc.within((x, y), half) {
                        ORANGE
                    } else if -edge <= rim {
                        mix(TILE, RIM, 0.34)
                    } else {
                        TILE
                    };
                    for c in 0..3 {
                        color[c] += paint[c];
                    }
                }
            }
            if covered == 0 {
                continue;
            }
            let i = (py * size + px) * 4;
            for c in 0..3 {
                out[i + c] = (color[c] / covered as f32).round() as u8;
            }
            out[i + 3] = ((covered as f32 / (SS * SS) as f32) * 255.0).round() as u8;
        }
    }
    out
}

/// The mark in one colour, for the tray (#479): the two dots and the arc
/// only, no tile, a little larger so it fills the square like other tray
/// icons. Straight-alpha RGBA, `size`×`size`.
// Only the Windows tray draws it; the build script and the other systems
// compile this file too.
#[allow(dead_code)]
pub fn render_glyph(size: usize, color: [u8; 3]) -> Vec<u8> {
    // Without the tile the mark spans about 60 of the 100 units wide; scale
    // it up to about 96 and draw it bolder, so it reads at 16 px.
    const SCALE: f32 = 1.18;
    let stroke = if size <= 32 { 13.0 } else { 11.6 };
    let dot = if size <= 32 { 10.6 } else { 10.0 };
    let unit = 100.0 / size as f32;
    let arc = Stroke::new(&arc_points());
    let mut out = vec![0u8; size * size * 4];
    for py in 0..size {
        for px in 0..size {
            let mut inside = 0usize;
            for sy in 0..SS {
                for sx in 0..SS {
                    let x = (px as f32 + (sx as f32 + 0.5) / SS as f32) * unit;
                    let y = (py as f32 + (sy as f32 + 0.5) / SS as f32) * unit;
                    // Back into the design grid.
                    let (dx, dy) = ((x - 50.0) / SCALE, (y - 50.0) / SCALE);
                    let (gx, gy) = (50.0 + dx, 50.0 + dy);
                    let half = stroke / 2.0;
                    let in_dot = |c: (f32, f32)| (gx - c.0).powi(2) + (gy - c.1).powi(2) <= dot * dot;
                    if in_dot(DOT_LEFT) || in_dot(DOT_RIGHT) || arc.within((gx, gy), half) {
                        inside += 1;
                    }
                }
            }
            if inside == 0 {
                continue;
            }
            let i = (py * size + px) * 4;
            out[i..i + 3].copy_from_slice(&color);
            out[i + 3] = ((inside as f32 / (SS * SS) as f32) * 255.0).round() as u8;
        }
    }
    out
}

fn mix(a: [f32; 3], b: [f32; 3], t: f32) -> [f32; 3] {
    [a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t]
}

/// How far (x, y) is outside the rounded square from `inset` to
/// `100 - inset` with corner radius `r` (negative inside).
fn rounded_square_distance(x: f32, y: f32, inset: f32, r: f32) -> f32 {
    let (lo, hi) = (inset + r, 100.0 - inset - r);
    let qx = (x.clamp(lo, hi) - x).abs();
    let qy = (y.clamp(lo, hi) - y).abs();
    if x > lo && x < hi || y > lo && y < hi {
        // Along a straight side.
        let to_x = (x - inset).min(100.0 - inset - x);
        let to_y = (y - inset).min(100.0 - inset - y);
        return -to_x.min(to_y);
    }
    (qx * qx + qy * qy).sqrt() - r
}

/// A polyline, with the box around its points. Most samples are far from
/// the arc, and the box rules them out without measuring every segment.
/// Drawing the icon at every size, as the app does at startup, took about
/// 375 ms that way and takes about 90 ms now.
struct Stroke {
    points: Vec<(f32, f32)>,
    min: (f32, f32),
    max: (f32, f32),
}

impl Stroke {
    fn new(points: &[(f32, f32)]) -> Self {
        let points = points.to_vec();
        let mut min = (f32::INFINITY, f32::INFINITY);
        let mut max = (f32::NEG_INFINITY, f32::NEG_INFINITY);
        for &(x, y) in &points {
            min = (min.0.min(x), min.1.min(y));
            max = (max.0.max(x), max.1.max(y));
        }
        Stroke { points, min, max }
    }

    /// Whether `p` is at most `half` from the polyline. Every segment lies
    /// in the box, so a point more than `half` outside it is too far. The
    /// extra unit is far more than any rounding, so the answer is always
    /// the one measuring every segment gives.
    fn within(&self, p: (f32, f32), half: f32) -> bool {
        let margin = half + 1.0;
        if p.0 < self.min.0 - margin
            || p.0 > self.max.0 + margin
            || p.1 < self.min.1 - margin
            || p.1 > self.max.1 + margin
        {
            return false;
        }
        self.points.windows(2).any(|w| {
            // The same test for each segment's own box.
            let (a, b) = (w[0], w[1]);
            if p.0 < a.0.min(b.0) - margin
                || p.0 > a.0.max(b.0) + margin
                || p.1 < a.1.min(b.1) - margin
                || p.1 > a.1.max(b.1) + margin
            {
                return false;
            }
            dist_to_segment(p, a, b) <= half
        })
    }
}

fn dist_to_segment(p: (f32, f32), a: (f32, f32), b: (f32, f32)) -> f32 {
    let (dx, dy) = (b.0 - a.0, b.1 - a.1);
    let len2 = dx * dx + dy * dy;
    let t = if len2 == 0.0 { 0.0 } else { (((p.0 - a.0) * dx + (p.1 - a.1) * dy) / len2).clamp(0.0, 1.0) };
    let (qx, qy) = (a.0 + t * dx, a.1 + t * dy);
    ((p.0 - qx).powi(2) + (p.1 - qy).powi(2)).sqrt()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pixel(img: &[u8], size: usize, x: usize, y: usize) -> [u8; 4] {
        let i = (y * size + x) * 4;
        [img[i], img[i + 1], img[i + 2], img[i + 3]]
    }

    #[test]
    fn corners_are_transparent_and_the_tile_is_cream() {
        let size = 64;
        let img = render(size);
        assert_eq!(img.len(), size * size * 4);
        assert_eq!(pixel(&img, size, 0, 0)[3], 0, "rounded corner");
        // The middle of the tile, below the arc: cream, opaque.
        let middle = pixel(&img, size, 32, 32);
        assert_eq!(middle, [0xFA, 0xF8, 0xF3, 255], "cream tile");
    }

    #[test]
    fn the_arc_and_both_dots_are_drawn() {
        let size = 128;
        let img = render(size);
        // Top of the arc, at the middle of the tile.
        let arc = pixel(&img, size, 64, 37);
        assert_eq!(arc, [0xE6, 0x5C, 0x00, 255], "orange arc, {arc:?}");
        // The dots, left and right where the arc ends.
        let left = pixel(&img, size, 25, 88);
        assert_eq!(left, [0x1F, 0x1E, 0x1B, 255], "left dot, {left:?}");
        let right = pixel(&img, size, 103, 88);
        assert_eq!(right, [0x1F, 0x1E, 0x1B, 255], "right dot, {right:?}");
    }

    #[test]
    fn the_glyph_is_one_colour_on_nothing() {
        for size in [16, 20, 24, 32] {
            let img = render_glyph(size, [255, 255, 255]);
            assert_eq!(pixel(&img, size, 0, 0)[3], 0, "corner at {size}");
            assert!(img.chunks(4).all(|p| p[3] == 0 || p[..3] == [255, 255, 255]));
            // Both dots: something drawn in the left and the right third.
            let drawn =
                |x0: usize, x1: usize| (0..size).any(|y| (x0..x1).any(|x| pixel(&img, size, x, y)[3] > 128));
            assert!(drawn(0, size / 3) && drawn(size * 2 / 3, size), "dots at {size}");
            // The arc: something drawn in the top half.
            assert!(
                (0..size / 2).any(|y| (0..size).any(|x| pixel(&img, size, x, y)[3] > 128)),
                "arc at {size}"
            );
        }
    }

    #[test]
    fn renders_every_tray_size() {
        for size in [16, 20, 24, 32, 48, 64, 256] {
            let img = render(size);
            assert!(img.chunks(4).any(|p| p[3] == 255), "{size}px has an opaque tile");
        }
    }
}
