// SPDX-License-Identifier: Apache-2.0
// Copyright 2025 The Android Open Source Project
// Material Rounded 1.7.8 path data from native-ui/src/main/kotlin/smallthingz/ui/icons/MaterialRoundedPaths.kt.
// Reverb glyphs preserve the provenance documented by native-ui/applications/reverb/docs/icons.md.
use crate::{draw::Icon, Canvas, Color, Paint, PathVerb, Point, Rect};
use PathVerb::{Close, Cubic, Line, Move, Quad};
const fn p(x: f32, y: f32) -> Point { Point::new(x, y) }
fn glyph(icon: Icon) -> Option<(&'static [PathVerb], f32)> {
    Some(match icon {
        Icon::Back => (BACK, 0.),
        Icon::GitHub => (GITHUB, 0.),
        Icon::Library => (LIBRARY, 0.),
        Icon::Settings => (SETTINGS, 0.),
        Icon::Warning => (WARNING, 0.),
        Icon::Looping => (LOOPING, 0.),
        Icon::Capture => (CAPTURE, 0.),
        Icon::Clear => (CLEAR, 0.),
        Icon::Save => (SAVE, 0.),
        Icon::Play => (PLAY, 0.),
        Icon::Pause => (PAUSE, 0.),
        Icon::Check => (CHECK, 0.),
        Icon::SelectAll => (SELECTALL, 0.),
        Icon::Share => (SHARE, 0.),
        Icon::Info => (INFO, 0.),
        Icon::Close => (CLOSE, 0.),
        Icon::Undo => (UNDO, 0.),
        Icon::Folder => (FOLDER, 0.),
        Icon::Plus => (PLUS, 0.),
        Icon::Copy => (COPY, 0.),
        Icon::Edit => (EDIT, 0.),
        Icon::AudioFile => (AUDIOFILE, 0.),
        Icon::Trim => (TRIM, 0.),
        Icon::BackgroundWarning => (BACKGROUNDWARNING, 0.),
        Icon::OneShot => (ONESHOT, 2.2),
        Icon::Range => (RANGE, 2.2),
        _ => return None,
    })
}

const BACK: &[PathVerb] = &[
    Move(p(19.0, 11.0)),
    Line(p(7.83, 11.0)),
    Line(p(12.71, 6.12)),
    Cubic(p(13.1, 5.73), p(13.1, 5.09), p(12.71, 4.7)),
    Cubic(p(12.32, 4.31), p(11.69, 4.31), p(11.3, 4.7)),
    Line(p(4.71, 11.29)),
    Cubic(p(4.32, 11.68), p(4.32, 12.31), p(4.71, 12.7)),
    Line(p(11.3, 19.29)),
    Cubic(p(11.69, 19.68), p(12.32, 19.68), p(12.71, 19.29)),
    Cubic(p(13.1, 18.9), p(13.1, 18.27), p(12.71, 17.88)),
    Line(p(7.83, 13.0)),
    Line(p(19.0, 13.0)),
    Cubic(p(19.55, 13.0), p(20.0, 12.55), p(20.0, 12.0)),
    Cubic(p(20.0, 11.45), p(19.55, 11.0), p(19.0, 11.0)),
    Close,
];

const LIBRARY: &[PathVerb] = &[
    Move(p(4.0, 10.5)),
    Cubic(p(3.17, 10.5), p(2.5, 11.17), p(2.5, 12.0)),
    Cubic(p(2.5, 12.83), p(3.17, 13.5), p(4.0, 13.5)),
    Cubic(p(4.83, 13.5), p(5.5, 12.83), p(5.5, 12.0)),
    Cubic(p(5.5, 11.17), p(4.83, 10.5), p(4.0, 10.5)),
    Close,
    Move(p(4.0, 4.5)),
    Cubic(p(3.17, 4.5), p(2.5, 5.17), p(2.5, 6.0)),
    Cubic(p(2.5, 6.83), p(3.17, 7.5), p(4.0, 7.5)),
    Cubic(p(4.83, 7.5), p(5.5, 6.83), p(5.5, 6.0)),
    Cubic(p(5.5, 5.17), p(4.83, 4.5), p(4.0, 4.5)),
    Close,
    Move(p(4.0, 16.5)),
    Cubic(p(3.17, 16.5), p(2.5, 17.18), p(2.5, 18.0)),
    Cubic(p(2.5, 18.82), p(3.18, 19.5), p(4.0, 19.5)),
    Cubic(p(4.82, 19.5), p(5.5, 18.82), p(5.5, 18.0)),
    Cubic(p(5.5, 17.18), p(4.83, 16.5), p(4.0, 16.5)),
    Close,
    Move(p(8.0, 19.0)),
    Line(p(20.0, 19.0)),
    Cubic(p(20.55, 19.0), p(21.0, 18.55), p(21.0, 18.0)),
    Cubic(p(21.0, 17.450001), p(20.55, 17.0), p(20.0, 17.0)),
    Line(p(8.0, 17.0)),
    Cubic(p(7.45, 17.0), p(7.0, 17.45), p(7.0, 18.0)),
    Cubic(p(7.0, 18.549999), p(7.45, 19.0), p(8.0, 19.0)),
    Close,
    Move(p(8.0, 13.0)),
    Line(p(20.0, 13.0)),
    Cubic(p(20.55, 13.0), p(21.0, 12.55), p(21.0, 12.0)),
    Cubic(p(21.0, 11.45), p(20.55, 11.0), p(20.0, 11.0)),
    Line(p(8.0, 11.0)),
    Cubic(p(7.45, 11.0), p(7.0, 11.45), p(7.0, 12.0)),
    Cubic(p(7.0, 12.55), p(7.45, 13.0), p(8.0, 13.0)),
    Close,
    Move(p(7.0, 6.0)),
    Cubic(p(7.0, 6.55), p(7.45, 7.0), p(8.0, 7.0)),
    Line(p(20.0, 7.0)),
    Cubic(p(20.55, 7.0), p(21.0, 6.55), p(21.0, 6.0)),
    Cubic(p(21.0, 5.45), p(20.55, 5.0), p(20.0, 5.0)),
    Line(p(8.0, 5.0)),
    Cubic(p(7.45, 5.0), p(7.0, 5.45), p(7.0, 6.0)),
    Close,
];

const SETTINGS: &[PathVerb] = &[
    Move(p(19.5, 12.0)),
    Cubic(p(19.5, 11.77), p(19.49, 11.55), p(19.47, 11.32)),
    Line(p(21.33, 9.91)),
    Cubic(p(21.73, 9.61), p(21.84, 9.05), p(21.59, 8.61)),
    Line(p(19.72, 5.38)),
    Cubic(p(19.47, 4.94), p(18.93, 4.76), p(18.47, 4.96)),
    Line(p(16.32, 5.87)),
    Cubic(p(15.95, 5.61), p(15.56, 5.38), p(15.15, 5.19)),
    Line(p(14.86, 2.88)),
    Cubic(p(14.8, 2.38), p(14.37, 2.0), p(13.87, 2.0)),
    Line(p(10.14, 2.0)),
    Cubic(p(9.63, 2.0), p(9.2, 2.38), p(9.14, 2.88)),
    Line(p(8.85, 5.19)),
    Cubic(p(8.44, 5.38), p(8.05, 5.61), p(7.68, 5.87)),
    Line(p(5.53, 4.96)),
    Cubic(p(5.07, 4.76), p(4.53, 4.94), p(4.28, 5.38)),
    Line(p(2.41, 8.62)),
    Cubic(p(2.16, 9.06), p(2.27, 9.61), p(2.67, 9.92)),
    Line(p(4.53, 11.33)),
    Cubic(p(4.51, 11.55), p(4.5, 11.770001), p(4.5, 12.0)),
    Cubic(p(4.5, 12.23), p(4.51, 12.45), p(4.53, 12.68)),
    Line(p(2.67, 14.09)),
    Cubic(p(2.27, 14.39), p(2.16, 14.95), p(2.41, 15.39)),
    Line(p(4.28, 18.62)),
    Cubic(p(4.53, 19.06), p(5.07, 19.24), p(5.53, 19.04)),
    Line(p(7.68, 18.13)),
    Cubic(p(8.05, 18.39), p(8.44, 18.62), p(8.85, 18.81)),
    Line(p(9.14, 21.12)),
    Cubic(p(9.2, 21.620001), p(9.63, 22.0), p(10.13, 22.0)),
    Line(p(13.86, 22.0)),
    Cubic(p(14.36, 22.0), p(14.79, 21.62), p(14.85, 21.12)),
    Line(p(15.14, 18.81)),
    Cubic(p(15.55, 18.62), p(15.94, 18.39), p(16.31, 18.13)),
    Line(p(18.46, 19.04)),
    Cubic(p(18.92, 19.24), p(19.46, 19.06), p(19.71, 18.62)),
    Line(p(21.58, 15.39)),
    Cubic(p(21.83, 14.95), p(21.72, 14.4), p(21.32, 14.09)),
    Line(p(19.46, 12.68)),
    Cubic(p(19.49, 12.45), p(19.5, 12.229999), p(19.5, 12.0)),
    Close,
    Move(p(12.04, 15.5)),
    Cubic(p(10.11, 15.5), p(8.54, 13.93), p(8.54, 12.0)),
    Cubic(p(8.54, 10.07), p(10.11, 8.5), p(12.04, 8.5)),
    Cubic(p(13.97, 8.5), p(15.54, 10.07), p(15.54, 12.0)),
    Cubic(p(15.54, 13.93), p(13.97, 15.5), p(12.04, 15.5)),
    Close,
];

const WARNING: &[PathVerb] = &[
    Move(p(4.47, 21.0)),
    Line(p(19.53, 21.0)),
    Cubic(p(21.07, 21.0), p(22.03, 19.33), p(21.26, 18.0)),
    Line(p(13.729999, 4.99)),
    Cubic(p(12.96, 3.66), p(11.039999, 3.66), p(10.269999, 4.99)),
    Line(p(2.74, 18.0)),
    Cubic(p(1.97, 19.33), p(2.93, 21.0), p(4.47, 21.0)),
    Close,
    Move(p(12.0, 14.0)),
    Cubic(p(11.45, 14.0), p(11.0, 13.55), p(11.0, 13.0)),
    Line(p(11.0, 11.0)),
    Cubic(p(11.0, 10.45), p(11.45, 10.0), p(12.0, 10.0)),
    Cubic(p(12.55, 10.0), p(13.0, 10.45), p(13.0, 11.0)),
    Line(p(13.0, 13.0)),
    Cubic(p(13.0, 13.55), p(12.55, 14.0), p(12.0, 14.0)),
    Close,
    Move(p(13.0, 18.0)),
    Line(p(11.0, 18.0)),
    Line(p(11.0, 16.0)),
    Line(p(13.0, 16.0)),
    Line(p(13.0, 18.0)),
    Close,
];

const LOOPING: &[PathVerb] = &[
    Move(p(12.0, 4.0)),
    Line(p(12.0, 2.21)),
    Cubic(p(12.0, 1.76), p(11.46, 1.54), p(11.15, 1.86)),
    Line(p(8.35, 4.65)),
    Cubic(p(8.15, 4.85), p(8.15, 5.16), p(8.35, 5.36)),
    Line(p(11.14, 8.15)),
    Cubic(p(11.46, 8.46), p(12.0, 8.24), p(12.0, 7.79)),
    Line(p(12.0, 6.0)),
    Cubic(p(15.31, 6.0), p(18.0, 8.69), p(18.0, 12.0)),
    Cubic(p(18.0, 12.79), p(17.85, 13.56), p(17.56, 14.25)),
    Cubic(p(17.41, 14.61), p(17.52, 15.02), p(17.79, 15.29)),
    Cubic(p(18.3, 15.8), p(19.16, 15.62), p(19.43, 14.95)),
    Cubic(p(19.8, 14.04), p(20.0, 13.04), p(20.0, 12.0)),
    Cubic(p(20.0, 7.58), p(16.42, 4.0), p(12.0, 4.0)),
    Close,
    Move(p(12.0, 18.0)),
    Cubic(p(8.69, 18.0), p(6.0, 15.31), p(6.0, 12.0)),
    Cubic(p(6.0, 11.21), p(6.15, 10.44), p(6.44, 9.75)),
    Cubic(p(6.59, 9.39), p(6.48, 8.98), p(6.21, 8.71)),
    Cubic(p(5.7, 8.2), p(4.84, 8.38), p(4.57, 9.05)),
    Cubic(p(4.2, 9.96), p(4.0, 10.96), p(4.0, 12.0)),
    Cubic(p(4.0, 16.42), p(7.58, 20.0), p(12.0, 20.0)),
    Line(p(12.0, 21.79)),
    Cubic(p(12.0, 22.24), p(12.54, 22.46), p(12.85, 22.14)),
    Line(p(15.64, 19.35)),
    Cubic(p(15.84, 19.15), p(15.84, 18.84), p(15.64, 18.64)),
    Line(p(12.85, 15.85)),
    Cubic(p(12.54, 15.54), p(12.0, 15.76), p(12.0, 16.21)),
    Line(p(12.0, 18.0)),
    Close,
];

const CAPTURE: &[PathVerb] = &[
    Move(p(8.0, 18.0)),
    Cubic(p(8.55, 18.0), p(9.0, 17.55), p(9.0, 17.0)),
    Line(p(9.0, 7.0)),
    Cubic(p(9.0, 6.45), p(8.55, 6.0), p(8.0, 6.0)),
    Cubic(p(7.45, 6.0), p(7.0, 6.45), p(7.0, 7.0)),
    Line(p(7.0, 17.0)),
    Cubic(p(7.0, 17.55), p(7.45, 18.0), p(8.0, 18.0)),
    Close,
    Move(p(12.0, 22.0)),
    Cubic(p(12.55, 22.0), p(13.0, 21.55), p(13.0, 21.0)),
    Line(p(13.0, 3.0)),
    Cubic(p(13.0, 2.45), p(12.55, 2.0), p(12.0, 2.0)),
    Cubic(p(11.45, 2.0), p(11.0, 2.45), p(11.0, 3.0)),
    Line(p(11.0, 21.0)),
    Cubic(p(11.0, 21.55), p(11.45, 22.0), p(12.0, 22.0)),
    Close,
    Move(p(4.0, 14.0)),
    Cubic(p(4.55, 14.0), p(5.0, 13.55), p(5.0, 13.0)),
    Line(p(5.0, 11.0)),
    Cubic(p(5.0, 10.45), p(4.55, 10.0), p(4.0, 10.0)),
    Cubic(p(3.45, 10.0), p(3.0, 10.45), p(3.0, 11.0)),
    Line(p(3.0, 13.0)),
    Cubic(p(3.0, 13.55), p(3.45, 14.0), p(4.0, 14.0)),
    Close,
    Move(p(16.0, 18.0)),
    Cubic(p(16.55, 18.0), p(17.0, 17.55), p(17.0, 17.0)),
    Line(p(17.0, 7.0)),
    Cubic(p(17.0, 6.45), p(16.55, 6.0), p(16.0, 6.0)),
    Cubic(p(15.450001, 6.0), p(15.0, 6.45), p(15.0, 7.0)),
    Line(p(15.0, 17.0)),
    Cubic(p(15.0, 17.55), p(15.45, 18.0), p(16.0, 18.0)),
    Close,
    Move(p(19.0, 11.0)),
    Line(p(19.0, 13.0)),
    Cubic(p(19.0, 13.55), p(19.45, 14.0), p(20.0, 14.0)),
    Cubic(p(20.549999, 14.0), p(21.0, 13.55), p(21.0, 13.0)),
    Line(p(21.0, 11.0)),
    Cubic(p(21.0, 10.45), p(20.55, 10.0), p(20.0, 10.0)),
    Cubic(p(19.450001, 10.0), p(19.0, 10.45), p(19.0, 11.0)),
    Close,
];

const CLEAR: &[PathVerb] = &[
    Move(p(6.0, 19.0)),
    Cubic(p(6.0, 20.1), p(6.9, 21.0), p(8.0, 21.0)),
    Line(p(16.0, 21.0)),
    Cubic(p(17.1, 21.0), p(18.0, 20.1), p(18.0, 19.0)),
    Line(p(18.0, 9.0)),
    Cubic(p(18.0, 7.9), p(17.1, 7.0), p(16.0, 7.0)),
    Line(p(8.0, 7.0)),
    Cubic(p(6.9, 7.0), p(6.0, 7.9), p(6.0, 9.0)),
    Line(p(6.0, 19.0)),
    Close,
    Move(p(18.0, 4.0)),
    Line(p(15.5, 4.0)),
    Line(p(14.79, 3.29)),
    Cubic(p(14.61, 3.11), p(14.35, 3.0), p(14.09, 3.0)),
    Line(p(9.91, 3.0)),
    Cubic(p(9.65, 3.0), p(9.39, 3.11), p(9.21, 3.29)),
    Line(p(8.5, 4.0)),
    Line(p(6.0, 4.0)),
    Cubic(p(5.45, 4.0), p(5.0, 4.45), p(5.0, 5.0)),
    Cubic(p(5.0, 5.55), p(5.45, 6.0), p(6.0, 6.0)),
    Line(p(18.0, 6.0)),
    Cubic(p(18.55, 6.0), p(19.0, 5.55), p(19.0, 5.0)),
    Cubic(p(19.0, 4.45), p(18.55, 4.0), p(18.0, 4.0)),
    Close,
];

const SAVE: &[PathVerb] = &[
    Move(p(17.59, 3.59)),
    Cubic(p(17.21, 3.21), p(16.7, 3.0), p(16.17, 3.0)),
    Line(p(5.0, 3.0)),
    Cubic(p(3.89, 3.0), p(3.0, 3.9), p(3.0, 5.0)),
    Line(p(3.0, 19.0)),
    Cubic(p(3.0, 20.1), p(3.9, 21.0), p(5.0, 21.0)),
    Line(p(19.0, 21.0)),
    Cubic(p(20.1, 21.0), p(21.0, 20.1), p(21.0, 19.0)),
    Line(p(21.0, 7.83)),
    Cubic(p(21.0, 7.3), p(20.79, 6.79), p(20.41, 6.42)),
    Line(p(17.59, 3.59)),
    Close,
    Move(p(12.0, 19.0)),
    Cubic(p(10.34, 19.0), p(9.0, 17.66), p(9.0, 16.0)),
    Cubic(p(9.0, 14.34), p(10.34, 13.0), p(12.0, 13.0)),
    Cubic(p(13.66, 13.0), p(15.0, 14.34), p(15.0, 16.0)),
    Cubic(p(15.0, 17.66), p(13.66, 19.0), p(12.0, 19.0)),
    Close,
    Move(p(13.0, 9.0)),
    Line(p(7.0, 9.0)),
    Cubic(p(5.9, 9.0), p(5.0, 8.1), p(5.0, 7.0)),
    Cubic(p(5.0, 5.9), p(5.9, 5.0), p(7.0, 5.0)),
    Line(p(13.0, 5.0)),
    Cubic(p(14.1, 5.0), p(15.0, 5.9), p(15.0, 7.0)),
    Cubic(p(15.0, 8.1), p(14.1, 9.0), p(13.0, 9.0)),
    Close,
];

const PLAY: &[PathVerb] = &[
    Move(p(8.0, 6.82)),
    Line(p(8.0, 17.18)),
    Cubic(p(8.0, 17.97), p(8.87, 18.45), p(9.54, 18.02)),
    Line(p(17.68, 12.84)),
    Cubic(p(18.3, 12.45), p(18.3, 11.55), p(17.68, 11.15)),
    Line(p(9.54, 5.98)),
    Cubic(p(8.87, 5.55), p(8.0, 6.03), p(8.0, 6.82)),
    Close,
];

const PAUSE: &[PathVerb] = &[
    Move(p(8.0, 19.0)),
    Cubic(p(9.1, 19.0), p(10.0, 18.1), p(10.0, 17.0)),
    Line(p(10.0, 7.0)),
    Cubic(p(10.0, 5.9), p(9.1, 5.0), p(8.0, 5.0)),
    Cubic(p(6.9, 5.0), p(6.0, 5.9), p(6.0, 7.0)),
    Line(p(6.0, 17.0)),
    Cubic(p(6.0, 18.1), p(6.9, 19.0), p(8.0, 19.0)),
    Close,
    Move(p(14.0, 7.0)),
    Line(p(14.0, 17.0)),
    Cubic(p(14.0, 18.1), p(14.9, 19.0), p(16.0, 19.0)),
    Cubic(p(17.1, 19.0), p(18.0, 18.1), p(18.0, 17.0)),
    Line(p(18.0, 7.0)),
    Cubic(p(18.0, 5.9), p(17.1, 5.0), p(16.0, 5.0)),
    Cubic(p(14.9, 5.0), p(14.0, 5.9), p(14.0, 7.0)),
    Close,
];

const CHECK: &[PathVerb] = &[
    Move(p(9.0, 16.17)),
    Line(p(5.53, 12.7)),
    Cubic(p(5.14, 12.31), p(4.51, 12.31), p(4.12, 12.7)),
    Cubic(p(3.73, 13.09), p(3.73, 13.72), p(4.12, 14.11)),
    Line(p(8.3, 18.29)),
    Cubic(p(8.69, 18.68), p(9.32, 18.68), p(9.71, 18.29)),
    Line(p(20.290001, 7.71)),
    Cubic(p(20.680001, 7.32), p(20.680001, 6.69), p(20.290001, 6.3)),
    Cubic(p(19.900001, 5.91), p(19.270001, 5.91), p(18.880001, 6.3)),
    Line(p(9.0, 16.17)),
    Close,
];

const SELECTALL: &[PathVerb] = &[
    Move(p(3.0, 5.0)),
    Line(p(5.0, 5.0)),
    Line(p(5.0, 3.0)),
    Cubic(p(3.9, 3.0), p(3.0, 3.9), p(3.0, 5.0)),
    Close,
    Move(p(3.0, 13.0)),
    Line(p(5.0, 13.0)),
    Line(p(5.0, 11.0)),
    Line(p(3.0, 11.0)),
    Line(p(3.0, 13.0)),
    Close,
    Move(p(7.0, 21.0)),
    Line(p(9.0, 21.0)),
    Line(p(9.0, 19.0)),
    Line(p(7.0, 19.0)),
    Line(p(7.0, 21.0)),
    Close,
    Move(p(3.0, 9.0)),
    Line(p(5.0, 9.0)),
    Line(p(5.0, 7.0)),
    Line(p(3.0, 7.0)),
    Line(p(3.0, 9.0)),
    Close,
    Move(p(13.0, 3.0)),
    Line(p(11.0, 3.0)),
    Line(p(11.0, 5.0)),
    Line(p(13.0, 5.0)),
    Line(p(13.0, 3.0)),
    Close,
    Move(p(19.0, 3.0)),
    Line(p(19.0, 5.0)),
    Line(p(21.0, 5.0)),
    Cubic(p(21.0, 3.9), p(20.1, 3.0), p(19.0, 3.0)),
    Close,
    Move(p(5.0, 21.0)),
    Line(p(5.0, 19.0)),
    Line(p(3.0, 19.0)),
    Cubic(p(3.0, 20.1), p(3.9, 21.0), p(5.0, 21.0)),
    Close,
    Move(p(3.0, 17.0)),
    Line(p(5.0, 17.0)),
    Line(p(5.0, 15.0)),
    Line(p(3.0, 15.0)),
    Line(p(3.0, 17.0)),
    Close,
    Move(p(9.0, 3.0)),
    Line(p(7.0, 3.0)),
    Line(p(7.0, 5.0)),
    Line(p(9.0, 5.0)),
    Line(p(9.0, 3.0)),
    Close,
    Move(p(11.0, 21.0)),
    Line(p(13.0, 21.0)),
    Line(p(13.0, 19.0)),
    Line(p(11.0, 19.0)),
    Line(p(11.0, 21.0)),
    Close,
    Move(p(19.0, 13.0)),
    Line(p(21.0, 13.0)),
    Line(p(21.0, 11.0)),
    Line(p(19.0, 11.0)),
    Line(p(19.0, 13.0)),
    Close,
    Move(p(19.0, 21.0)),
    Cubic(p(20.1, 21.0), p(21.0, 20.1), p(21.0, 19.0)),
    Line(p(19.0, 19.0)),
    Line(p(19.0, 21.0)),
    Close,
    Move(p(19.0, 9.0)),
    Line(p(21.0, 9.0)),
    Line(p(21.0, 7.0)),
    Line(p(19.0, 7.0)),
    Line(p(19.0, 9.0)),
    Close,
    Move(p(19.0, 17.0)),
    Line(p(21.0, 17.0)),
    Line(p(21.0, 15.0)),
    Line(p(19.0, 15.0)),
    Line(p(19.0, 17.0)),
    Close,
    Move(p(15.0, 21.0)),
    Line(p(17.0, 21.0)),
    Line(p(17.0, 19.0)),
    Line(p(15.0, 19.0)),
    Line(p(15.0, 21.0)),
    Close,
    Move(p(15.0, 5.0)),
    Line(p(17.0, 5.0)),
    Line(p(17.0, 3.0)),
    Line(p(15.0, 3.0)),
    Line(p(15.0, 5.0)),
    Close,
    Move(p(8.0, 17.0)),
    Line(p(16.0, 17.0)),
    Cubic(p(16.55, 17.0), p(17.0, 16.55), p(17.0, 16.0)),
    Line(p(17.0, 8.0)),
    Cubic(p(17.0, 7.45), p(16.55, 7.0), p(16.0, 7.0)),
    Line(p(8.0, 7.0)),
    Cubic(p(7.45, 7.0), p(7.0, 7.45), p(7.0, 8.0)),
    Line(p(7.0, 16.0)),
    Cubic(p(7.0, 16.55), p(7.45, 17.0), p(8.0, 17.0)),
    Close,
    Move(p(9.0, 9.0)),
    Line(p(15.0, 9.0)),
    Line(p(15.0, 15.0)),
    Line(p(9.0, 15.0)),
    Line(p(9.0, 9.0)),
    Close,
];

const SHARE: &[PathVerb] = &[
    Move(p(18.0, 16.08)),
    Cubic(p(17.24, 16.08), p(16.56, 16.38), p(16.04, 16.85)),
    Line(p(8.91, 12.7)),
    Cubic(p(8.96, 12.47), p(9.0, 12.24), p(9.0, 12.0)),
    Cubic(p(9.0, 11.76), p(8.96, 11.53), p(8.91, 11.3)),
    Line(p(15.96, 7.19)),
    Cubic(p(16.5, 7.69), p(17.21, 8.0), p(18.0, 8.0)),
    Cubic(p(19.66, 8.0), p(21.0, 6.66), p(21.0, 5.0)),
    Cubic(p(21.0, 3.34), p(19.66, 2.0), p(18.0, 2.0)),
    Cubic(p(16.34, 2.0), p(15.0, 3.34), p(15.0, 5.0)),
    Cubic(p(15.0, 5.24), p(15.04, 5.47), p(15.09, 5.7)),
    Line(p(8.04, 9.81)),
    Cubic(p(7.5, 9.31), p(6.79, 9.0), p(6.0, 9.0)),
    Cubic(p(4.34, 9.0), p(3.0, 10.34), p(3.0, 12.0)),
    Cubic(p(3.0, 13.66), p(4.34, 15.0), p(6.0, 15.0)),
    Cubic(p(6.79, 15.0), p(7.5, 14.69), p(8.04, 14.19)),
    Line(p(15.16, 18.35)),
    Cubic(p(15.11, 18.56), p(15.08, 18.78), p(15.08, 19.0)),
    Cubic(p(15.08, 20.61), p(16.39, 21.92), p(18.0, 21.92)),
    Cubic(p(19.610001, 21.92), p(20.92, 20.61), p(20.92, 19.0)),
    Cubic(p(20.92, 17.389999), p(19.61, 16.08), p(18.0, 16.08)),
    Close,
];

const INFO: &[PathVerb] = &[
    Move(p(12.0, 2.0)),
    Cubic(p(6.48, 2.0), p(2.0, 6.48), p(2.0, 12.0)),
    Cubic(p(2.0, 17.52), p(6.48, 22.0), p(12.0, 22.0)),
    Cubic(p(17.52, 22.0), p(22.0, 17.52), p(22.0, 12.0)),
    Cubic(p(22.0, 6.48), p(17.52, 2.0), p(12.0, 2.0)),
    Close,
    Move(p(12.0, 17.0)),
    Cubic(p(11.45, 17.0), p(11.0, 16.55), p(11.0, 16.0)),
    Line(p(11.0, 12.0)),
    Cubic(p(11.0, 11.45), p(11.45, 11.0), p(12.0, 11.0)),
    Cubic(p(12.55, 11.0), p(13.0, 11.45), p(13.0, 12.0)),
    Line(p(13.0, 16.0)),
    Cubic(p(13.0, 16.55), p(12.55, 17.0), p(12.0, 17.0)),
    Close,
    Move(p(13.0, 9.0)),
    Line(p(11.0, 9.0)),
    Line(p(11.0, 7.0)),
    Line(p(13.0, 7.0)),
    Line(p(13.0, 9.0)),
    Close,
];

const CLOSE: &[PathVerb] = &[
    Move(p(18.299999, 5.71)),
    Cubic(p(17.909999, 5.32), p(17.279999, 5.32), p(16.889999, 5.71)),
    Line(p(12.0, 10.59)),
    Line(p(7.11, 5.7)),
    Cubic(p(6.72, 5.31), p(6.09, 5.31), p(5.7, 5.7)),
    Cubic(p(5.31, 6.09), p(5.31, 6.72), p(5.7, 7.11)),
    Line(p(10.59, 12.0)),
    Line(p(5.7, 16.889999)),
    Cubic(p(5.31, 17.279999), p(5.31, 17.909999), p(5.7, 18.299999)),
    Cubic(p(6.09, 18.689999), p(6.72, 18.689999), p(7.11, 18.299999)),
    Line(p(12.0, 13.41)),
    Line(p(16.89, 18.3)),
    Cubic(p(17.28, 18.69), p(17.91, 18.69), p(18.3, 18.3)),
    Cubic(p(18.69, 17.91), p(18.69, 17.28), p(18.3, 16.89)),
    Line(p(13.41, 12.0)),
    Line(p(18.3, 7.11)),
    Cubic(p(18.68, 6.73), p(18.68, 6.09), p(18.3, 5.71)),
    Close,
];

const UNDO: &[PathVerb] = &[
    Move(p(12.5, 8.0)),
    Cubic(p(9.85, 8.0), p(7.45, 8.99), p(5.6, 10.6)),
    Line(p(3.71, 8.71)),
    Cubic(p(3.08, 8.08), p(2.0, 8.52), p(2.0, 9.41)),
    Line(p(2.0, 15.0)),
    Cubic(p(2.0, 15.55), p(2.45, 16.0), p(3.0, 16.0)),
    Line(p(8.59, 16.0)),
    Cubic(p(9.48, 16.0), p(9.93, 14.92), p(9.3, 14.29)),
    Line(p(7.39, 12.38)),
    Cubic(p(8.78, 11.22), p(10.55, 10.5), p(12.51, 10.5)),
    Cubic(p(15.67, 10.5), p(18.4, 12.34), p(19.7, 15.0)),
    Cubic(p(19.97, 15.56), p(20.61, 15.84), p(21.2, 15.64)),
    Cubic(p(21.91, 15.41), p(22.27, 14.6), p(21.95, 13.92)),
    Cubic(p(20.23, 10.42), p(16.65, 8.0), p(12.5, 8.0)),
    Close,
];

const FOLDER: &[PathVerb] = &[
    Move(p(10.59, 4.59)),
    Cubic(p(10.21, 4.21), p(9.7, 4.0), p(9.17, 4.0)),
    Line(p(4.0, 4.0)),
    Cubic(p(2.9, 4.0), p(2.01, 4.9), p(2.01, 6.0)),
    Line(p(2.0, 18.0)),
    Cubic(p(2.0, 19.1), p(2.9, 20.0), p(4.0, 20.0)),
    Line(p(20.0, 20.0)),
    Cubic(p(21.1, 20.0), p(22.0, 19.1), p(22.0, 18.0)),
    Line(p(22.0, 8.0)),
    Cubic(p(22.0, 6.9), p(21.1, 6.0), p(20.0, 6.0)),
    Line(p(12.0, 6.0)),
    Line(p(10.59, 4.59)),
    Close,
];

const PLUS: &[PathVerb] = &[
    Move(p(18.0, 13.0)),
    Line(p(13.0, 13.0)),
    Line(p(13.0, 18.0)),
    Cubic(p(13.0, 18.55), p(12.55, 19.0), p(12.0, 19.0)),
    Cubic(p(11.45, 19.0), p(11.0, 18.55), p(11.0, 18.0)),
    Line(p(11.0, 13.0)),
    Line(p(6.0, 13.0)),
    Cubic(p(5.45, 13.0), p(5.0, 12.55), p(5.0, 12.0)),
    Cubic(p(5.0, 11.45), p(5.45, 11.0), p(6.0, 11.0)),
    Line(p(11.0, 11.0)),
    Line(p(11.0, 6.0)),
    Cubic(p(11.0, 5.45), p(11.45, 5.0), p(12.0, 5.0)),
    Cubic(p(12.55, 5.0), p(13.0, 5.45), p(13.0, 6.0)),
    Line(p(13.0, 11.0)),
    Line(p(18.0, 11.0)),
    Cubic(p(18.55, 11.0), p(19.0, 11.45), p(19.0, 12.0)),
    Cubic(p(19.0, 12.55), p(18.55, 13.0), p(18.0, 13.0)),
    Close,
];

const COPY: &[PathVerb] = &[
    Move(p(15.0, 20.0)),
    Line(p(5.0, 20.0)),
    Line(p(5.0, 7.0)),
    Cubic(p(5.0, 6.45), p(4.55, 6.0), p(4.0, 6.0)),
    Line(p(4.0, 6.0)),
    Cubic(p(3.45, 6.0), p(3.0, 6.45), p(3.0, 7.0)),
    Line(p(3.0, 20.0)),
    Cubic(p(3.0, 21.1), p(3.9, 22.0), p(5.0, 22.0)),
    Line(p(15.0, 22.0)),
    Cubic(p(15.55, 22.0), p(16.0, 21.55), p(16.0, 21.0)),
    Line(p(16.0, 21.0)),
    Cubic(p(16.0, 20.450001), p(15.55, 20.0), p(15.0, 20.0)),
    Close,
    Move(p(20.0, 16.0)),
    Line(p(20.0, 4.0)),
    Cubic(p(20.0, 2.9), p(19.1, 2.0), p(18.0, 2.0)),
    Line(p(9.0, 2.0)),
    Cubic(p(7.9, 2.0), p(7.0, 2.9), p(7.0, 4.0)),
    Line(p(7.0, 16.0)),
    Cubic(p(7.0, 17.1), p(7.9, 18.0), p(9.0, 18.0)),
    Line(p(18.0, 18.0)),
    Cubic(p(19.1, 18.0), p(20.0, 17.1), p(20.0, 16.0)),
    Close,
    Move(p(18.0, 16.0)),
    Line(p(9.0, 16.0)),
    Line(p(9.0, 4.0)),
    Line(p(18.0, 4.0)),
    Line(p(18.0, 16.0)),
    Close,
];

const EDIT: &[PathVerb] = &[
    Move(p(3.0, 17.459999)),
    Line(p(3.0, 20.499999)),
    Cubic(p(3.0, 20.779999), p(3.22, 20.999999), p(3.5, 20.999999)),
    Line(p(6.54, 20.999999)),
    Cubic(p(6.67, 20.999999), p(6.8, 20.949999), p(6.89, 20.849999)),
    Line(p(17.809999, 9.94)),
    Line(p(14.059999, 6.19)),
    Line(p(3.15, 17.1)),
    Cubic(p(3.05, 17.2), p(3.0, 17.32), p(3.0, 17.46)),
    Close,
    Move(p(20.709999, 7.04)),
    Cubic(p(21.099999, 6.65), p(21.099999, 6.02), p(20.709999, 5.63)),
    Line(p(18.369999, 3.29)),
    Cubic(p(17.979999, 2.9), p(17.349999, 2.9), p(16.959999, 3.29)),
    Line(p(15.129999, 5.12)),
    Line(p(18.879999, 8.87)),
    Line(p(20.709999, 7.04)),
    Close,
];

const AUDIOFILE: &[PathVerb] = &[
    Move(p(19.41, 7.41)),
    Line(p(14.58, 2.58)),
    Cubic(p(14.21, 2.21), p(13.7, 2.0), p(13.17, 2.0)),
    Line(p(6.0, 2.0)),
    Cubic(p(4.9, 2.0), p(4.01, 2.9), p(4.01, 4.0)),
    Line(p(4.0, 20.0)),
    Cubic(p(4.0, 21.1), p(4.89, 22.0), p(5.99, 22.0)),
    Line(p(18.0, 22.0)),
    Cubic(p(19.1, 22.0), p(20.0, 21.1), p(20.0, 20.0)),
    Line(p(20.0, 8.83)),
    Cubic(p(20.0, 8.3), p(19.790001, 7.79), p(19.41, 7.41)),
    Close,
    Move(p(15.0, 13.0)),
    Line(p(13.0, 13.0)),
    Line(p(13.0, 16.61)),
    Cubic(p(13.0, 17.89), p(12.0, 19.02), p(10.72, 19.0)),
    Cubic(p(9.28, 18.98), p(8.16, 17.61), p(8.59, 16.09)),
    Cubic(p(8.8, 15.37), p(9.39, 14.78), p(10.12, 14.58)),
    Cubic(p(10.82, 14.39), p(11.48, 14.53), p(12.0, 14.87)),
    Line(p(12.0, 12.0)),
    Cubic(p(12.0, 11.45), p(12.45, 11.0), p(13.0, 11.0)),
    Line(p(15.0, 11.0)),
    Cubic(p(15.55, 11.0), p(16.0, 11.45), p(16.0, 12.0)),
    Cubic(p(16.0, 12.55), p(15.55, 13.0), p(15.0, 13.0)),
    Close,
    Move(p(14.0, 9.0)),
    Cubic(p(13.45, 9.0), p(13.0, 8.55), p(13.0, 8.0)),
    Line(p(13.0, 3.5)),
    Line(p(18.5, 9.0)),
    Line(p(14.0, 9.0)),
    Close,
];

const TRIM: &[PathVerb] = &[
    Move(p(9.64, 7.64)),
    Cubic(p(9.93, 7.02), p(10.06, 6.31), p(9.98, 5.55)),
    Cubic(p(9.79, 3.82), p(8.44, 2.35), p(6.72, 2.06)),
    Cubic(p(3.95, 1.58), p(1.58, 3.95), p(2.060001, 6.71)),
    Cubic(p(2.360001, 8.43), p(3.82, 9.78), p(5.550001, 9.97)),
    Cubic(p(6.310001, 10.05), p(7.010001, 9.92), p(7.64, 9.63)),
    Line(p(10.0, 12.0)),
    Line(p(7.64, 14.36)),
    Cubic(p(7.02, 14.07), p(6.31, 13.94), p(5.55, 14.02)),
    Cubic(p(3.82, 14.21), p(2.35, 15.56), p(2.06, 17.28)),
    Cubic(p(1.58, 20.05), p(3.95, 22.41), p(6.71, 21.93)),
    Cubic(p(8.43, 21.63), p(9.78, 20.17), p(9.97, 18.44)),
    Cubic(p(10.05, 17.68), p(9.92, 16.98), p(9.63, 16.35)),
    Line(p(12.0, 14.0)),
    Line(p(19.59, 21.59)),
    Cubic(p(20.48, 22.48), p(22.0, 21.85), p(22.0, 20.59)),
    Line(p(22.0, 20.58)),
    Cubic(p(22.0, 20.21), p(21.85, 19.85), p(21.59, 19.58)),
    Line(p(9.64, 7.64)),
    Close,
    Move(p(6.0, 8.0)),
    Cubic(p(4.9, 8.0), p(4.0, 7.11), p(4.0, 6.0)),
    Cubic(p(4.0, 4.89), p(4.9, 4.0), p(6.0, 4.0)),
    Cubic(p(7.1, 4.0), p(8.0, 4.89), p(8.0, 6.0)),
    Cubic(p(8.0, 7.11), p(7.1, 8.0), p(6.0, 8.0)),
    Close,
    Move(p(6.0, 20.0)),
    Cubic(p(4.9, 20.0), p(4.0, 19.11), p(4.0, 18.0)),
    Cubic(p(4.0, 16.889999), p(4.9, 16.0), p(6.0, 16.0)),
    Cubic(p(7.1, 16.0), p(8.0, 16.89), p(8.0, 18.0)),
    Cubic(p(8.0, 19.110001), p(7.1, 20.0), p(6.0, 20.0)),
    Close,
    Move(p(12.0, 12.5)),
    Cubic(p(11.72, 12.5), p(11.5, 12.28), p(11.5, 12.0)),
    Cubic(p(11.5, 11.72), p(11.72, 11.5), p(12.0, 11.5)),
    Cubic(p(12.28, 11.5), p(12.5, 11.72), p(12.5, 12.0)),
    Cubic(p(12.5, 12.28), p(12.28, 12.5), p(12.0, 12.5)),
    Close,
    Move(p(19.59, 2.41)),
    Line(p(13.0, 9.0)),
    Line(p(15.0, 11.0)),
    Line(p(21.59, 4.41)),
    Cubic(p(21.85, 4.15), p(22.0, 3.79), p(22.0, 3.41)),
    Line(p(22.0, 3.4)),
    Cubic(p(22.0, 2.15), p(20.48, 1.52), p(19.59, 2.41)),
    Close,
];

const BACKGROUNDWARNING: &[PathVerb] = &[
    Move(p(11.3, 2.26)),
    Line(p(5.3, 4.51)),
    Cubic(p(4.52, 4.81), p(4.0, 5.55), p(4.0, 6.39)),
    Line(p(4.0, 11.09)),
    Cubic(p(4.0, 16.14), p(7.41, 20.85), p(12.0, 21.999999)),
    Cubic(p(16.59, 20.849999), p(20.0, 16.139999), p(20.0, 11.09)),
    Line(p(20.0, 6.39)),
    Cubic(p(20.0, 5.56), p(19.48, 4.81), p(18.7, 4.52)),
    Line(p(12.7, 2.27)),
    Cubic(p(12.25, 2.09), p(11.75, 2.09), p(11.3, 2.26)),
    Close,
    Move(p(12.0, 16.0)),
    Line(p(12.0, 16.0)),
    Cubic(p(11.45, 16.0), p(11.0, 15.55), p(11.0, 15.0)),
    Line(p(11.0, 15.0)),
    Cubic(p(11.0, 14.45), p(11.45, 14.0), p(12.0, 14.0)),
    Line(p(12.0, 14.0)),
    Cubic(p(12.55, 14.0), p(13.0, 14.45), p(13.0, 15.0)),
    Line(p(13.0, 15.0)),
    Cubic(p(13.0, 15.55), p(12.55, 16.0), p(12.0, 16.0)),
    Close,
    Move(p(12.0, 12.0)),
    Line(p(12.0, 12.0)),
    Cubic(p(11.45, 12.0), p(11.0, 11.55), p(11.0, 11.0)),
    Line(p(11.0, 8.0)),
    Cubic(p(11.0, 7.45), p(11.45, 7.0), p(12.0, 7.0)),
    Line(p(12.0, 7.0)),
    Cubic(p(12.55, 7.0), p(13.0, 7.45), p(13.0, 8.0)),
    Line(p(13.0, 11.0)),
    Cubic(p(13.0, 11.55), p(12.55, 12.0), p(12.0, 12.0)),
    Close,
];

const ONESHOT: &[PathVerb] = &[
    Move(p(5.0, 5.0)),
    Line(p(5.0, 19.0)),
    Move(p(8.5, 12.0)),
    Line(p(19.0, 12.0)),
    Move(p(15.0, 8.0)),
    Line(p(19.0, 12.0)),
    Line(p(15.0, 16.0)),
];

const RANGE: &[PathVerb] = &[
    Move(p(5.0, 5.0)),
    Line(p(5.0, 19.0)),
    Move(p(19.0, 5.0)),
    Line(p(19.0, 19.0)),
    Move(p(8.5, 8.0)),
    Line(p(15.5, 8.0)),
    Move(p(12.0, 11.0)),
    Line(p(12.0, 17.0)),
    Move(p(9.25, 14.5)),
    Line(p(12.0, 17.25)),
    Line(p(14.75, 14.5)),
];

fn transform(v: PathVerb, map: impl Fn(Point) -> Point) -> PathVerb {
    match v {
        Move(a) => Move(map(a)),
        Line(a) => Line(map(a)),
        Quad(a, b) => Quad(map(a), map(b)),
        Cubic(a, b, c) => Cubic(map(a), map(b), map(c)),
        Close => Close,
    }
}
pub(crate) fn draw(c: &mut dyn Canvas, icon: Icon, r: Rect, color: Color, rtl: bool) -> bool {
    let Some((path, width)) = glyph(icon) else { return false; };
    let mirror = rtl && matches!(icon, Icon::Back | Icon::Undo | Icon::Library);
    let map = |p: Point| Point::new(r.left + (if mirror { 24. - p.x } else { p.x }) * r.width() / 24.,
        r.top + p.y * r.height() / 24.);
    let path: Vec<_> = path.iter().copied().map(|v| transform(v, map)).collect();
    let paint = if width > 0. { Paint::Stroke { color, width: width * r.width().min(r.height()) / 24. } }
        else { Paint::Fill(color) };
    c.path(&path, paint);
    true
}

const N: usize = 128;
struct Morph {
    back: [Point; N], rtl_back: [Point; N], warning: Vec<[Point; N]>,
}
static MORPH: std::sync::OnceLock<Morph> = std::sync::OnceLock::new();
pub(crate) fn back_to_warning(c: &mut dyn Canvas, r: Rect, progress: f32, color: Color, rtl: bool) {
    if progress >= 1. { draw(c, Icon::Warning, r, color, rtl); return; }
    if progress <= 0. { draw(c, Icon::Back, r, color, rtl); return; }
    let data = MORPH.get_or_init(|| {
        let warning = resample(&polylines(WARNING));
        let back = resample(&polylines(BACK)).remove(0);
        let reflected = back.map(|p| Point::new(24. - p.x, p.y));
        Morph { back: align(back, &warning[0]), rtl_back: align(reflected, &warning[0]), warning }
    });
    let from = if rtl { &data.rtl_back } else { &data.back };
    let mut verbs = Vec::with_capacity(data.warning.len() * (N + 1));
    for (i, contour) in data.warning.iter().enumerate() {
        for (j, target) in contour.iter().enumerate() {
            let source = if i == 0 { from[j] } else { Point::new(12., 12.) };
            let mixed = lerp(source, *target, progress);
            let point = Point::new(r.left + mixed.x * r.width() / 24., r.top + mixed.y * r.height() / 24.);
            verbs.push(if j == 0 { Move(point) } else { Line(point) });
        }
        verbs.push(Close);
    }
    c.path(&verbs, Paint::Fill(color));
}
fn lerp(a: Point, b: Point, t: f32) -> Point { Point::new(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t) }
fn polylines(path: &[PathVerb]) -> Vec<Vec<Point>> {
    let mut result = Vec::new();
    let mut points = Vec::new();
    let mut prev = Point::default();
    let close = |result: &mut Vec<Vec<Point>>, points: &mut Vec<Point>| {
        if points.len() > 1 {
            let first = points[0];
            points.push(first);
            result.push(std::mem::take(points));
        } else { points.clear(); }
    };
    for verb in path {
        match *verb {
            Move(p) => { close(&mut result, &mut points); points.push(p); prev = p; }
            Line(p) => { points.push(p); prev = p; }
            Quad(a, b) => {
                for i in 1..=12 {
                    let q = i as f32 / 12.;
                    points.push(lerp(lerp(prev, a, q), lerp(a, b, q), q));
                }
                prev = b;
            }
            Cubic(a, b, c) => {
                for i in 1..=12 {
                    let q = i as f32 / 12.;
                    let d = lerp(lerp(prev, a, q), lerp(a, b, q), q);
                    let e = lerp(lerp(a, b, q), lerp(b, c, q), q);
                    points.push(lerp(d, e, q));
                }
                prev = c;
            }
            Close => close(&mut result, &mut points),
        }
    }
    close(&mut result, &mut points);
    result
}
fn resample(contours: &[Vec<Point>]) -> Vec<[Point; N]> {
    contours.iter().map(|pts| {
        let mut lengths = Vec::with_capacity(pts.len());
        let mut total = 0.;
        lengths.push(total);
        for pair in pts.windows(2) {
            total += (pair[1].x - pair[0].x).hypot(pair[1].y - pair[0].y);
            lengths.push(total);
        }
        let mut edge = 0;
        std::array::from_fn(|i| {
            let at = total * i as f32 / N as f32;
            while edge + 2 < pts.len() && lengths[edge + 1] <= at { edge += 1; }
            let d = (lengths[edge + 1] - lengths[edge]).max(f32::EPSILON);
            lerp(pts[edge], pts[edge + 1], (at - lengths[edge]) / d)
        })
    }).collect()
}
fn align(mut from: [Point; N], target: &[Point; N]) -> [Point; N] {
    let area = |pts: &[Point; N]| (0..N).map(|i| {
        let a = pts[i]; let b = pts[(i + 1) % N]; a.x * b.y - b.x * a.y
    }).sum::<f32>();
    if area(&from) * area(target) < 0. { from.reverse(); }
    let offset = (0..N).min_by(|a, b| {
        let cost = |offset| (0..N).map(|i| {
            let p = from[(offset + i) % N]; let q = target[i];
            (p.x - q.x).powi(2) + (p.y - q.y).powi(2)
        }).sum::<f32>();
        cost(*a).total_cmp(&cost(*b))
    }).unwrap_or_default();
    from.rotate_left(offset);
    from
}

// Existing app ic_github.xml / shared ReverbIconPaths GitHub asset.
const GITHUB: &[PathVerb] = &[
    Move(p(12.0, 2.0)),
    Cubic(p(6.48, 2.0), p(2.0, 6.58), p(2.0, 12.22)),
    Cubic(p(2.0, 16.72), p(4.87, 20.53), p(8.84, 21.87)),
    Cubic(p(9.34, 21.97), p(9.52, 21.65), p(9.52, 21.38)),
    Cubic(p(9.52, 21.14), p(9.51, 20.34), p(9.51, 19.49)),
    Cubic(p(6.73, 20.11), p(6.14, 18.28), p(6.14, 18.28)),
    Cubic(p(5.69, 17.1), p(5.03, 16.79), p(5.03, 16.79)),
    Cubic(p(4.12, 16.15), p(5.1, 16.16), p(5.1, 16.16)),
    Cubic(p(6.1, 16.23), p(6.63, 17.21), p(6.63, 17.21)),
    Cubic(p(7.53, 18.78), p(8.99, 18.33), p(9.57, 18.06)),
    Cubic(p(9.66, 17.39), p(9.92, 16.94), p(10.2, 16.69)),
    Cubic(p(7.98, 16.43), p(5.65, 15.55), p(5.65, 11.63)),
    Cubic(p(5.65, 10.51), p(6.04, 9.6), p(6.68, 8.88)),
    Cubic(p(6.58, 8.62), p(6.23, 7.57), p(6.78, 6.15)),
    Cubic(p(6.78, 6.15), p(7.62, 5.87), p(9.53, 7.2)),
    Cubic(p(10.33, 6.97), p(11.18, 6.85), p(12.03, 6.85)),
    Cubic(p(12.88, 6.85), p(13.73, 6.97), p(14.53, 7.2)),
    Cubic(p(16.44, 5.87), p(17.28, 6.15), p(17.28, 6.15)),
    Cubic(p(17.83, 7.57), p(17.48, 8.62), p(17.38, 8.88)),
    Cubic(p(18.02, 9.6), p(18.41, 10.51), p(18.41, 11.63)),
    Cubic(p(18.41, 15.56), p(16.08, 16.43), p(13.85, 16.68)),
    Cubic(p(14.21, 17.0), p(14.53, 17.61), p(14.53, 18.56)),
    Cubic(p(14.53, 19.92), p(14.52, 21.01), p(14.52, 21.34)),
    Cubic(p(14.52, 21.61), p(14.7, 21.94), p(15.21, 21.83)),
    Cubic(p(19.13, 20.52), p(22.0, 16.72), p(22.0, 12.22)),
    Cubic(p(22.0, 6.58), p(17.52, 2.0), p(12.0, 2.0)),
    Close,
];
