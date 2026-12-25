use crate::i18n;
use eframe::egui::{self, Color32, FontId, Pos2, Stroke};
use std::time::{Duration, Instant};

const BULB_COLORS: [Color32; 5] = [
    Color32::from_rgb(34, 211, 238),  // cyan
    Color32::from_rgb(236, 72, 153),  // pink
    Color32::from_rgb(250, 204, 21),  // gold
    Color32::from_rgb(74, 222, 128),  // emerald
    Color32::from_rgb(168, 85, 247),  // purple
];

struct Bulb {
    color: Color32,
    phase: f32,
    popped: bool,
}

struct Spark {
    pos: Pos2,
    vel: egui::Vec2,
    color: Color32,
    life: f32,
    max_life: f32,
}

enum MascotPhase {
    Idle,
    Walking,
    Repairing {
        target_idx: usize,
        timer: f32,
        spark_acc: f32,
    },
    Leaving {
        exit_right: bool,
    },
}

struct RepairMascot {
    phase: MascotPhase,
    x: f32,
    facing_right: bool,
    walk_phase: f32,
    wait_timer: f32,
}

impl RepairMascot {
    fn new() -> Self {
        Self {
            phase: MascotPhase::Idle,
            x: 0.0,
            facing_right: true,
            walk_phase: 0.0,
            wait_timer: 0.0,
        }
    }
}

pub struct GarlandState {
    bulbs: Vec<Bulb>,
    sparks: Vec<Spark>,
    last_frame: Instant,
    mascot: RepairMascot,
    all_popped_triggered: bool,
    rng_state: u64,
}

impl Default for GarlandState {
    fn default() -> Self {
        Self::new()
    }
}

impl GarlandState {
    pub fn new() -> Self {
        Self {
            bulbs: Vec::new(),
            sparks: Vec::new(),
            last_frame: Instant::now(),
            mascot: RepairMascot::new(),
            all_popped_triggered: false,
            rng_state: 0x9E37_79B9_7F4A_7C15,
        }
    }

    fn next_f32(&mut self) -> f32 {
        self.rng_state = self
            .rng_state
            .wrapping_mul(6364136223846793005)
            .wrapping_add(1442695040888963407);
        ((self.rng_state >> 40) as u32) as f32 / (u32::MAX >> 8) as f32
    }

    fn ensure_bulb_count(&mut self, count: usize) {
        while self.bulbs.len() < count {
            let idx = self.bulbs.len();
            self.bulbs.push(Bulb {
                color: BULB_COLORS[idx % BULB_COLORS.len()],
                phase: idx as f32 * 0.9,
                popped: false,
            });
        }
        if self.bulbs.len() > count {
            self.bulbs.truncate(count);
        }
    }

    fn spawn_sparks(&mut self, center: Pos2, color: Color32) {
        for _ in 0..14 {
            let angle = self.next_f32() * std::f32::consts::TAU;
            let speed = 35.0 + self.next_f32() * 95.0;
            let max_life = 0.35 + self.next_f32() * 0.25;
            self.sparks.push(Spark {
                pos: center,
                vel: egui::vec2(angle.cos() * speed, angle.sin() * speed - 20.0),
                color,
                life: max_life,
                max_life,
            });
        }
    }

    fn spawn_repair_sparks(&mut self, center: Pos2, count: usize, color_override: Option<Color32>) {
        const REPAIR_COLORS: [Color32; 3] = [
            Color32::from_rgb(253, 224, 71),  // warm yellow
            Color32::from_rgb(251, 191, 36),  // amber
            Color32::from_rgb(255, 250, 225), // soft white
        ];
        for i in 0..count {
            let angle = -std::f32::consts::PI * (0.15 + self.next_f32() * 0.70);
            let speed = if color_override.is_some() {
                32.0 + self.next_f32() * 68.0
            } else {
                22.0 + self.next_f32() * 48.0
            };
            let max_life = if color_override.is_some() {
                0.30 + self.next_f32() * 0.20
            } else {
                0.20 + self.next_f32() * 0.16
            };
            let color = match color_override {
                Some(c) if i % 3 != 0 => c,
                Some(_) => Color32::from_rgb(255, 252, 230),
                None => REPAIR_COLORS[(self.next_f32() * REPAIR_COLORS.len() as f32) as usize % REPAIR_COLORS.len()],
            };
            self.sparks.push(Spark {
                pos: center,
                vel: egui::vec2(angle.cos() * speed, angle.sin() * speed - 8.0),
                color,
                life: max_life,
                max_life,
            });
        }
    }

    #[inline]
    fn bulb_sag(idx: usize) -> f32 {
        ((idx as f32 * 0.85).sin().abs()) * 4.0 + 1.5
    }

    #[inline]
    fn bulb_x(rect: egui::Rect, count: usize, idx: usize) -> f32 {
        let step = rect.width() / count as f32;
        rect.left() + (idx as f32 + 0.5) * step
    }

    fn wire_y_at(rect: egui::Rect, count: usize, wire_y_base: f32, x: f32) -> f32 {
        if count == 0 {
            return wire_y_base;
        }
        let step = rect.width() / count as f32;
        if x <= rect.left() {
            return wire_y_base;
        }
        let first_x = rect.left() + 0.5 * step;
        let first_y = wire_y_base + Self::bulb_sag(0);
        if x <= first_x {
            let t = ((x - rect.left()) / (first_x - rect.left()).max(0.001)).clamp(0.0, 1.0);
            return wire_y_base + (first_y - wire_y_base) * t;
        }
        for i in 0..count.saturating_sub(1) {
            let x0 = rect.left() + (i as f32 + 0.5) * step;
            let x1 = rect.left() + (i as f32 + 1.5) * step;
            if x <= x1 {
                let y0 = wire_y_base + Self::bulb_sag(i);
                let y1 = wire_y_base + Self::bulb_sag(i + 1);
                let t = ((x - x0) / (x1 - x0).max(0.001)).clamp(0.0, 1.0);
                return y0 + (y1 - y0) * t;
            }
        }
        let last_x = rect.left() + (count as f32 - 0.5) * step;
        let last_y = wire_y_base + Self::bulb_sag(count - 1);
        if x >= rect.right() {
            return wire_y_base;
        }
        let t = ((x - last_x) / (rect.right() - last_x).max(0.001)).clamp(0.0, 1.0);
        last_y + (wire_y_base - last_y) * t
    }

    fn nearest_popped_to(&self, rect: egui::Rect, x: f32) -> Option<usize> {
        let count = self.bulbs.len();
        if count == 0 {
            return None;
        }
        let mut best: Option<(usize, f32)> = None;
        for (i, b) in self.bulbs.iter().enumerate() {
            if b.popped {
                let dist = (Self::bulb_x(rect, count, i) - x).abs();
                if best.map_or(true, |(_, bd)| dist < bd) {
                    best = Some((i, dist));
                }
            }
        }
        best.map(|(i, _)| i)
    }

    fn draw_mascot(
        painter: &egui::Painter,
        rect: egui::Rect,
        count: usize,
        wire_y_base: f32,
        x: f32,
        facing_right: bool,
        walk_phase: f32,
        repair_timer: Option<f32>,
    ) {
        let wire_y = Self::wire_y_at(rect, count, wire_y_base, x);
        let bounce = if repair_timer.is_some() {
            -1.2
        } else {
            walk_phase.sin().abs() * 1.6
        };
        let base_y = (wire_y + 1.5 - bounce).max(rect.top() + 17.5);
        let dir = if facing_right { 1.0 } else { -1.0 };

        // Tiny boots swinging while walking
        let swing = if repair_timer.is_some() {
            0.0
        } else {
            walk_phase.sin() * 1.8
        };
        let boot_color = Color32::from_rgb(30, 27, 42);
        painter.circle_filled(Pos2::new(x - 1.6 + swing, base_y), 1.35, boot_color);
        painter.circle_filled(Pos2::new(x + 1.6 - swing, base_y), 1.35, boot_color);

        // Festive red coat body
        let body_center = Pos2::new(x, base_y - 3.3);
        painter.circle_filled(body_center, 3.2, Color32::from_rgb(225, 29, 72));
        // Tiny white belly/trim dot
        painter.circle_filled(
            Pos2::new(x + dir * 0.7, base_y - 2.6),
            0.95,
            Color32::from_rgb(248, 250, 252),
        );

        // Head
        let head_center = Pos2::new(x, base_y - 7.3);
        painter.circle_filled(head_center, 2.7, Color32::from_rgb(253, 230, 208));
        // Eye
        painter.circle_filled(
            Pos2::new(x + dir * 1.05, base_y - 7.5),
            0.6,
            Color32::from_rgb(24, 24, 32),
        );
        // Rosy cheek
        painter.circle_filled(
            Pos2::new(x + dir * 1.6, base_y - 6.7),
            0.55,
            Color32::from_rgba_unmultiplied(244, 114, 182, 165),
        );

        // Santa hat (leaning slightly backward)
        let tip = Pos2::new(x - dir * 2.8, base_y - 12.2);
        let brim_l = Pos2::new(x - 2.8, base_y - 9.3);
        let brim_r = Pos2::new(x + 2.8, base_y - 9.3);
        painter.add(egui::Shape::convex_polygon(
            vec![brim_l, brim_r, tip],
            Color32::from_rgb(220, 38, 38),
            Stroke::NONE,
        ));
        // Fluffy white brim
        painter.line_segment(
            [brim_l, brim_r],
            Stroke::new(1.8_f32, Color32::from_rgb(248, 250, 252)),
        );
        // White pom-pom at tip
        painter.circle_filled(tip, 1.25, Color32::from_rgb(255, 255, 255));

        // Swinging tiny metallic wrench / hammer while repairing
        if let Some(t) = repair_timer {
            let hand = Pos2::new(x + dir * 3.0, base_y - 3.8);
            let angle = (t * 19.0).sin() * 0.65;
            // Base direction angled down toward bulb socket
            let base_dir = if facing_right {
                0.75 + angle
            } else {
                std::f32::consts::PI - 0.75 - angle
            };
            let handle_len = 5.4;
            let tip_pos = Pos2::new(
                hand.x + base_dir.cos() * handle_len,
                hand.y + base_dir.sin() * handle_len,
            );
            // Wooden/steel handle
            painter.line_segment(
                [hand, tip_pos],
                Stroke::new(1.3_f32, Color32::from_rgb(217, 160, 102)),
            );
            // Perpendicular silver hammer/wrench head
            let perp = egui::vec2(-base_dir.sin(), base_dir.cos()) * 2.1;
            painter.line_segment(
                [tip_pos - perp, tip_pos + perp],
                Stroke::new(2.0_f32, Color32::from_rgb(226, 232, 240)),
            );
        }
    }

    /// Renders the interactive garland bar. Returns `true` on the frame all bulbs become popped.
    pub fn render_garland_bar(&mut self, ctx: &egui::Context) -> bool {
        let now = Instant::now();
        let dt = (now - self.last_frame).as_secs_f32().clamp(0.0, 0.1);
        self.last_frame = now;
        let time = ctx.input(|i| i.time) as f32;

        // Update sparks
        for sp in &mut self.sparks {
            sp.life -= dt;
            sp.pos += sp.vel * dt;
            sp.vel.y += 180.0 * dt;
        }
        self.sparks.retain(|s| s.life > 0.0);

        let mut just_all_popped = false;

        egui::TopBottomPanel::top("winter_garland_bar")
            .exact_height(44.0)
            .show_separator_line(false)
            .frame(
                egui::Frame::none()
                    .fill(Color32::from_rgb(11, 15, 25))
                    .inner_margin(egui::Margin::ZERO),
            )
            .show(ctx, |ui| {
                let rect = ui.max_rect();
                let resp = ui.allocate_rect(rect, egui::Sense::click());
                let painter = ui.painter();

                let count = ((rect.width() / 46.0).floor() as usize).clamp(6, 40);
                self.ensure_bulb_count(count);

                let step = rect.width() / count as f32;
                let wire_y_base = rect.top() + 16.5;

                // Sagging wire segments
                let mut prev = Pos2::new(rect.left(), wire_y_base);
                for i in 0..count {
                    let bx = rect.left() + (i as f32 + 0.5) * step;
                    let sag = Self::bulb_sag(i);
                    let curr = Pos2::new(bx, wire_y_base + sag);
                    painter.line_segment(
                        [prev, curr],
                        Stroke::new(1.5_f32, Color32::from_rgb(42, 54, 82)),
                    );
                    prev = curr;
                }
                painter.line_segment(
                    [prev, Pos2::new(rect.right(), wire_y_base)],
                    Stroke::new(1.5_f32, Color32::from_rgb(42, 54, 82)),
                );

                // Click detection on bulbs
                let clicked_pos = if resp.clicked() {
                    resp.interact_pointer_pos()
                } else {
                    None
                };
                let mut hovered_bulb = false;
                let pointer_pos = ui.input(|i| i.pointer.hover_pos());

                let mut to_spark: Option<(Pos2, Color32)> = None;
                let mut popped_this_frame = false;
                for i in 0..count {
                    let bx = rect.left() + (i as f32 + 0.5) * step;
                    let sag = Self::bulb_sag(i);
                    let cap_pos = Pos2::new(bx, wire_y_base + sag);
                    let bulb_center = Pos2::new(bx, cap_pos.y + 8.0);

                    if let Some(pp) = pointer_pos {
                        if pp.distance(bulb_center) <= 13.0 {
                            hovered_bulb = true;
                        }
                    }
                    if let Some(cp) = clicked_pos {
                        if cp.distance(bulb_center) <= 15.0 {
                            let b = &mut self.bulbs[i];
                            if !b.popped {
                                b.popped = true;
                                popped_this_frame = true;
                                to_spark = Some((bulb_center, b.color));
                            } else {
                                b.popped = false;
                            }
                        }
                    }

                    // Socket cap
                    painter.rect_filled(
                        egui::Rect::from_center_size(
                            Pos2::new(bx, cap_pos.y + 1.5),
                            egui::vec2(6.0, 4.0),
                        ),
                        1.5,
                        Color32::from_rgb(72, 86, 114),
                    );

                    let b = &self.bulbs[i];
                    if b.popped {
                        // Broken socket outline
                        painter.circle_stroke(
                            bulb_center,
                            3.6,
                            Stroke::new(
                                1.0_f32,
                                Color32::from_rgba_unmultiplied(90, 104, 132, 130),
                            ),
                        );
                    } else {
                        let pulse = 0.78 + 0.22 * (time * 2.6 + b.phase).sin();
                        let glow_alpha = (55.0 * pulse) as u8;
                        let halo_alpha = (28.0 * pulse) as u8;
                        let c = b.color;
                        painter.circle_filled(
                            bulb_center,
                            11.5,
                            Color32::from_rgba_unmultiplied(c.r(), c.g(), c.b(), halo_alpha),
                        );
                        painter.circle_filled(
                            bulb_center,
                            7.6,
                            Color32::from_rgba_unmultiplied(c.r(), c.g(), c.b(), glow_alpha),
                        );
                        painter.circle_filled(bulb_center, 4.8, c);
                        // Glass specular highlight
                        painter.circle_filled(
                            Pos2::new(bulb_center.x - 1.5, bulb_center.y - 1.5),
                            1.5,
                            Color32::from_rgba_unmultiplied(255, 255, 255, 190),
                        );
                    }
                }

                if let Some((pos, col)) = to_spark {
                    self.spawn_sparks(pos, col);
                }

                // Reset wait timer when popping while mascot is idle so user can pop all in a row
                if popped_this_frame && matches!(self.mascot.phase, MascotPhase::Idle) {
                    self.mascot.wait_timer = 0.0;
                }

                // Edge-trigger when all bulbs are popped
                if !self.bulbs.is_empty() && self.bulbs.iter().all(|b| b.popped) {
                    if !self.all_popped_triggered {
                        self.all_popped_triggered = true;
                        just_all_popped = true;
                    }
                } else {
                    self.all_popped_triggered = false;
                }

                // Update repair mascot state machine
                let mut repair_spark_req: Option<(Pos2, usize, Option<Color32>)> = None;
                match self.mascot.phase {
                    MascotPhase::Idle => {
                        if self.bulbs.iter().any(|b| b.popped) {
                            self.mascot.wait_timer += dt;
                            if self.mascot.wait_timer >= 2.4 {
                                let left_cand = self.nearest_popped_to(rect, rect.left());
                                let right_cand = self.nearest_popped_to(rect, rect.right());
                                let (spawn_left, _target_idx) = match (left_cand, right_cand) {
                                    (Some(li), Some(ri)) => {
                                        let dl =
                                            (Self::bulb_x(rect, count, li) - rect.left()).abs();
                                        let dr =
                                            (Self::bulb_x(rect, count, ri) - rect.right()).abs();
                                        if dl <= dr {
                                            (true, li)
                                        } else {
                                            (false, ri)
                                        }
                                    }
                                    (Some(li), None) => (true, li),
                                    (None, Some(ri)) => (false, ri),
                                    (None, None) => (true, 0),
                                };
                                if self.bulbs.iter().any(|b| b.popped) {
                                    self.mascot.x = if spawn_left {
                                        rect.left() - 14.0
                                    } else {
                                        rect.right() + 14.0
                                    };
                                    self.mascot.facing_right = spawn_left;
                                    self.mascot.walk_phase = 0.0;
                                    self.mascot.wait_timer = 0.0;
                                    self.mascot.phase = MascotPhase::Walking;
                                }
                            }
                        } else {
                            self.mascot.wait_timer = 0.0;
                        }
                    }
                    MascotPhase::Walking => {
                        if let Some(next_idx) = self.nearest_popped_to(rect, self.mascot.x) {
                            let target_bx = Self::bulb_x(rect, count, next_idx);
                            let diff = target_bx - self.mascot.x;
                            self.mascot.facing_right = diff >= 0.0;
                            self.mascot.walk_phase += dt * 12.0;
                            let step_x = 125.0 * dt;
                            if diff.abs() <= 2.0 || diff.abs() <= step_x {
                                self.mascot.x = target_bx;
                                self.mascot.phase = MascotPhase::Repairing {
                                    target_idx: next_idx,
                                    timer: 0.0,
                                    spark_acc: 0.0,
                                };
                            } else {
                                self.mascot.x += diff.signum() * step_x;
                            }
                        } else {
                            let exit_right = self.mascot.x >= rect.center().x;
                            self.mascot.phase = MascotPhase::Leaving { exit_right };
                        }
                    }
                    MascotPhase::Repairing {
                        target_idx,
                        mut timer,
                        mut spark_acc,
                    } => {
                        if target_idx >= self.bulbs.len() || !self.bulbs[target_idx].popped {
                            if self.nearest_popped_to(rect, self.mascot.x).is_some() {
                                self.mascot.phase = MascotPhase::Walking;
                            } else {
                                let exit_right = self.mascot.x >= rect.center().x;
                                self.mascot.phase = MascotPhase::Leaving { exit_right };
                            }
                        } else {
                            let bx = Self::bulb_x(rect, count, target_idx);
                            let cap_y = wire_y_base + Self::bulb_sag(target_idx);
                            self.mascot.x = bx;
                            timer += dt;
                            spark_acc += dt;
                            if spark_acc >= 0.16 {
                                spark_acc -= 0.16;
                                repair_spark_req =
                                    Some((Pos2::new(bx, cap_y + 4.0), 3, None));
                            }
                            if timer >= 0.90 {
                                let col = self.bulbs[target_idx].color;
                                self.bulbs[target_idx].popped = false;
                                repair_spark_req =
                                    Some((Pos2::new(bx, cap_y + 8.0), 6, Some(col)));
                                if self.nearest_popped_to(rect, self.mascot.x).is_some() {
                                    self.mascot.phase = MascotPhase::Walking;
                                } else {
                                    let exit_right = self.mascot.x >= rect.center().x;
                                    self.mascot.phase = MascotPhase::Leaving { exit_right };
                                }
                            } else {
                                self.mascot.phase = MascotPhase::Repairing {
                                    target_idx,
                                    timer,
                                    spark_acc,
                                };
                            }
                        }
                    }
                    MascotPhase::Leaving { exit_right } => {
                        if self.nearest_popped_to(rect, self.mascot.x).is_some() {
                            self.mascot.phase = MascotPhase::Walking;
                        } else {
                            let exit_x = if exit_right {
                                rect.right() + 16.0
                            } else {
                                rect.left() - 16.0
                            };
                            self.mascot.facing_right = exit_right;
                            self.mascot.walk_phase += dt * 13.0;
                            let dir = if exit_right { 1.0 } else { -1.0 };
                            self.mascot.x += dir * 135.0 * dt;
                            if (exit_right && self.mascot.x >= exit_x)
                                || (!exit_right && self.mascot.x <= exit_x)
                            {
                                self.mascot.phase = MascotPhase::Idle;
                                self.mascot.wait_timer = 0.0;
                            }
                        }
                    }
                }

                if let Some((pos, cnt, col_opt)) = repair_spark_req {
                    self.spawn_repair_sparks(pos, cnt, col_opt);
                }

                // Draw mascot above wire
                if !matches!(self.mascot.phase, MascotPhase::Idle) {
                    let repair_timer = match self.mascot.phase {
                        MascotPhase::Repairing { timer, .. } => Some(timer),
                        _ => None,
                    };
                    Self::draw_mascot(
                        painter,
                        rect,
                        count,
                        wire_y_base,
                        self.mascot.x,
                        self.mascot.facing_right,
                        self.mascot.walk_phase,
                        repair_timer,
                    );
                }

                if hovered_bulb {
                    ctx.set_cursor_icon(egui::CursorIcon::PointingHand);
                }

                // Draw sparks (pop + repair)
                for sp in &self.sparks {
                    let frac = (sp.life / sp.max_life).clamp(0.0, 1.0);
                    let a = (frac * 255.0) as u8;
                    painter.circle_filled(
                        sp.pos,
                        1.4 + frac * 1.8,
                        Color32::from_rgba_unmultiplied(
                            sp.color.r(),
                            sp.color.g(),
                            sp.color.b(),
                            a,
                        ),
                    );
                }
            });

        let fast = !self.sparks.is_empty() || !matches!(self.mascot.phase, MascotPhase::Idle);
        let delay_ms = if fast { 16 } else { 50 };
        ctx.request_repaint_after(Duration::from_millis(delay_ms));
        just_all_popped
    }
}

struct Snowflake {
    x: f32,
    y: f32,
    radius: f32,
    speed: f32,
    drift_phase: f32,
    drift_amp: f32,
    alpha: u8,
}

pub struct SnowState {
    flakes: Vec<Snowflake>,
    last_frame: Instant,
    initialized_size: egui::Vec2,
    rng_state: u64,
    easter_egg_started: Option<Instant>,
    snow_tap_times: Vec<Instant>,
}

impl Default for SnowState {
    fn default() -> Self {
        Self::new()
    }
}

impl SnowState {
    pub fn new() -> Self {
        Self {
            flakes: Vec::new(),
            last_frame: Instant::now(),
            initialized_size: egui::Vec2::ZERO,
            rng_state: 0xD1B5_4A32_D192_ED03,
            easter_egg_started: None,
            snow_tap_times: Vec::new(),
        }
    }

    #[allow(dead_code)]
    pub fn is_easter_egg_active(&self) -> bool {
        self.easter_egg_started.is_some()
    }

    pub fn trigger_easter_egg(&mut self) {
        self.easter_egg_started = Some(Instant::now());
    }

    pub fn register_snow_toggle_tap(&mut self) {
        let now = Instant::now();
        self.snow_tap_times.push(now);
        self.snow_tap_times
            .retain(|t| now.duration_since(*t) <= Duration::from_millis(2500));
        if self.snow_tap_times.len() >= 5 {
            self.snow_tap_times.clear();
            self.trigger_easter_egg();
        }
    }

    fn easter_egg_alpha(&mut self, now: Instant) -> f32 {
        let Some(started) = self.easter_egg_started else {
            return 0.0;
        };
        let elapsed = now.duration_since(started).as_secs_f32();
        const FADE_IN: f32 = 0.55;
        const HOLD: f32 = 3.5;
        const FADE_OUT: f32 = 0.85;
        const TOTAL: f32 = FADE_IN + HOLD + FADE_OUT;

        if elapsed >= TOTAL {
            self.easter_egg_started = None;
            return 0.0;
        }
        let smoothstep = |t: f32| {
            let c = t.clamp(0.0, 1.0);
            c * c * (3.0 - 2.0 * c)
        };
        if elapsed < FADE_IN {
            smoothstep(elapsed / FADE_IN)
        } else if elapsed < FADE_IN + HOLD {
            1.0
        } else {
            1.0 - smoothstep((elapsed - FADE_IN - HOLD) / FADE_OUT)
        }
    }

    fn next_f32(state: &mut u64) -> f32 {
        *state = state
            .wrapping_mul(6364136223846793005)
            .wrapping_add(1442695040888963407);
        ((*state >> 40) as u32) as f32 / (u32::MAX >> 8) as f32
    }

    fn init_flakes(&mut self, size: egui::Vec2) {
        self.flakes.clear();
        let w = size.x.max(100.0);
        let h = size.y.max(100.0);
        let rng = &mut self.rng_state;
        for _ in 0..75 {
            let x = Self::next_f32(rng) * w;
            let y = Self::next_f32(rng) * h;
            let radius = 1.2 + Self::next_f32(rng) * 2.4;
            let speed = 24.0 + Self::next_f32(rng) * 44.0;
            let drift_phase = Self::next_f32(rng) * std::f32::consts::TAU;
            let drift_amp = 8.0 + Self::next_f32(rng) * 22.0;
            let alpha = (75.0 + Self::next_f32(rng) * 135.0) as u8;
            self.flakes.push(Snowflake {
                x,
                y,
                radius,
                speed,
                drift_phase,
                drift_amp,
                alpha,
            });
        }
        self.initialized_size = size;
    }

    /// Renders falling snow (and the hidden easter egg overlay) on a non-interactive painter layer.
    pub fn render_snow_overlay(&mut self, ctx: &egui::Context, enabled: bool) {
        let now = Instant::now();
        let egg_alpha = self.easter_egg_alpha(now);
        if !enabled && egg_alpha <= 0.0 {
            self.last_frame = now;
            return;
        }
        let screen = ctx.screen_rect();
        if screen.width() < 20.0 || screen.height() < 20.0 {
            self.last_frame = now;
            return;
        }

        let painter = ctx.layer_painter(egui::LayerId::new(
            egui::Order::Foreground,
            egui::Id::new("winter_snow_overlay"),
        ));

        if enabled {
            if self.flakes.is_empty()
                || (screen.size() - self.initialized_size).length() > 240.0
            {
                self.init_flakes(screen.size());
            }

            let dt = (now - self.last_frame).as_secs_f32().clamp(0.0, 0.1);
            let time = ctx.input(|i| i.time) as f32;

            let w = screen.width();
            let h = screen.height();
            let rng = &mut self.rng_state;
            for f in &mut self.flakes {
                f.y += f.speed * dt;
                let sway = (time * 0.9 + f.drift_phase).sin() * f.drift_amp;
                if f.y > h + 6.0 {
                    f.y = -6.0;
                    f.x = Self::next_f32(rng) * w;
                }
                let draw_x = screen.left() + (f.x + sway).rem_euclid(w);
                let draw_y = screen.top() + f.y;
                painter.circle_filled(
                    Pos2::new(draw_x, draw_y),
                    f.radius,
                    Color32::from_rgba_unmultiplied(232, 244, 255, f.alpha),
                );
            }
        }
        self.last_frame = now;

        if egg_alpha > 0.0 {
            let msg = i18n::tr("Пользуйся с удовольствием :)", "Enjoy! :)");
            let mut job = egui::text::LayoutJob::default();
            job.append(
                msg,
                0.0,
                egui::TextFormat {
                    font_id: FontId::proportional(14.5),
                    color: Color32::WHITE,
                    italics: true,
                    ..Default::default()
                },
            );
            let galley = painter.layout_job(job);
            let half_w = galley.size().x * 0.5;
            let half_h = galley.size().y * 0.5;

            let center_x = screen.center().x;
            let center_y = screen.bottom() - 16.0;

            let pill_rect = egui::Rect::from_center_size(
                Pos2::new(center_x, center_y),
                egui::vec2(galley.size().x + 28.0, 24.0),
            );
            painter.rect_filled(
                pill_rect,
                egui::Rounding::same(12.0),
                Color32::from_rgba_unmultiplied(11, 14, 23, (220.0 * egg_alpha) as u8),
            );
            painter.rect_stroke(
                pill_rect,
                egui::Rounding::same(12.0),
                egui::Stroke::new(1.0_f32, Color32::from_rgba_unmultiplied(56, 189, 248, (110.0 * egg_alpha) as u8)),
            );

            let text_pos = Pos2::new(center_x - half_w, center_y - half_h);
            let glow_col =
                Color32::from_rgba_unmultiplied(248, 232, 120, (38.0 * egg_alpha) as u8);
            let shadow_col =
                Color32::from_rgba_unmultiplied(90, 70, 14, (130.0 * egg_alpha) as u8);
            let main_col =
                Color32::from_rgba_unmultiplied(248, 230, 110, (238.0 * egg_alpha) as u8);

            for offset in [
                egui::vec2(-1.0, 0.0),
                egui::vec2(1.0, 0.0),
                egui::vec2(0.0, -1.0),
                egui::vec2(0.0, 1.0),
            ] {
                painter.add(
                    egui::epaint::TextShape::new(text_pos + offset, galley.clone(), glow_col)
                        .with_angle(-0.045),
                );
            }
            painter.add(
                egui::epaint::TextShape::new(
                    text_pos + egui::vec2(1.2, 1.6),
                    galley.clone(),
                    shadow_col,
                )
                .with_angle(-0.045),
            );
            painter.add(
                egui::epaint::TextShape::new(text_pos, galley, main_col).with_angle(-0.045),
            );
        }

        ctx.request_repaint_after(Duration::from_millis(if egg_alpha > 0.0 { 16 } else { 33 }));
    }
}
