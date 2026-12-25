use std::fs::File;
use std::io::{BufReader, BufWriter, Read, Write};
use std::path::Path;

const TS_PACKET_SIZE: usize = 188;
const AAC_SAMPLE_RATES: [u32; 13] = [
    96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
];

struct VideoSample {
    data: Vec<u8>,
    pts: u64,
    dts: u64,
    is_keyframe: bool,
}

struct AudioSample {
    data: Vec<u8>,
}

struct PesBuffer {
    data: Vec<u8>,
    started: bool,
}

impl PesBuffer {
    fn new() -> Self {
        Self {
            data: Vec::new(),
            started: false,
        }
    }
}

struct AudioConfig {
    object_type: u8,
    sample_rate_idx: u8,
    channel_cfg: u8,
    sample_rate: u32,
}

pub fn remux_ts_to_mp4(ts_path: &Path, mp4_path: &Path) -> Result<(), String> {
    let mut reader = BufReader::with_capacity(256 * 1024, File::open(ts_path).map_err(|e| e.to_string())?);
    let mut buf = Vec::new();
    reader.read_to_end(&mut buf).map_err(|e| e.to_string())?;
    let mp4_bytes = remux_ts_bytes(&buf)?;
    let mut writer = BufWriter::with_capacity(256 * 1024, File::create(mp4_path).map_err(|e| e.to_string())?);
    writer.write_all(&mp4_bytes).map_err(|e| e.to_string())?;
    writer.flush().map_err(|e| e.to_string())?;
    Ok(())
}

pub fn remux_ts_bytes(ts_data: &[u8]) -> Result<Vec<u8>, String> {
    let mut pos = 0usize;
    let mut pmt_pid: Option<u16> = None;
    let mut video_pid: Option<u16> = None;
    let mut audio_pid: Option<u16> = None;

    let mut video_pes = PesBuffer::new();
    let mut audio_pes = PesBuffer::new();

    let mut sps: Option<Vec<u8>> = None;
    let mut pps: Option<Vec<u8>> = None;
    let mut video_samples: Vec<VideoSample> = Vec::new();

    let mut audio_cfg: Option<AudioConfig> = None;
    let mut audio_samples: Vec<AudioSample> = Vec::new();
    let mut audio_carry: Vec<u8> = Vec::new();

    while pos + TS_PACKET_SIZE <= ts_data.len() {
        if ts_data[pos] != 0x47 {
            pos += 1;
            continue;
        }
        let pkt = &ts_data[pos..pos + TS_PACKET_SIZE];
        pos += TS_PACKET_SIZE;

        let pusi = (pkt[1] & 0x40) != 0;
        let pid = (((pkt[1] & 0x1F) as u16) << 8) | (pkt[2] as u16);
        let afc = (pkt[3] >> 4) & 0x03;

        let mut payload_start = 4usize;
        if afc == 2 {
            continue; // adaptation only
        } else if afc == 3 {
            let af_len = pkt[4] as usize;
            payload_start = 5 + af_len;
            if payload_start >= TS_PACKET_SIZE {
                continue;
            }
        }
        let payload = &pkt[payload_start..];
        if payload.is_empty() {
            continue;
        }

        if pid == 0 {
            if let Some(found) = parse_pat(payload, pusi) {
                pmt_pid = Some(found);
            }
            continue;
        }

        if Some(pid) == pmt_pid && (video_pid.is_none() || audio_pid.is_none()) {
            let (v, a) = parse_pmt(payload, pusi);
            if v.is_some() {
                video_pid = v;
            }
            if a.is_some() {
                audio_pid = a;
            }
            continue;
        }

        if Some(pid) == video_pid {
            if pusi && video_pes.started && !video_pes.data.is_empty() {
                flush_video_pes(&video_pes.data, &mut sps, &mut pps, &mut video_samples);
                video_pes.data.clear();
            }
            if pusi {
                video_pes.started = true;
            }
            if video_pes.started {
                video_pes.data.extend_from_slice(payload);
            }
        } else if Some(pid) == audio_pid {
            if pusi && audio_pes.started && !audio_pes.data.is_empty() {
                flush_audio_pes(&audio_pes.data, &mut audio_carry, &mut audio_cfg, &mut audio_samples);
                audio_pes.data.clear();
            }
            if pusi {
                audio_pes.started = true;
            }
            if audio_pes.started {
                audio_pes.data.extend_from_slice(payload);
            }
        } else if audio_pid.is_none() && Some(pid) != video_pid && pusi {
            // Fallback: detect ADTS AAC PES stream (0xC0..=0xDF) when PMT omits or uses non-standard audio descriptor
            if let Some((off, _, _)) = parse_pes_header(payload) {
                let stream_id = payload[3];
                if (0xC0..=0xDF).contains(&stream_id)
                    && off + 7 <= payload.len()
                    && payload[off..].windows(2).any(|w| w[0] == 0xFF && (w[1] & 0xF6) == 0xF0)
                {
                    audio_pid = Some(pid);
                    audio_pes.started = true;
                    audio_pes.data.extend_from_slice(payload);
                }
            }
        }
    }

    if video_pes.started && !video_pes.data.is_empty() {
        flush_video_pes(&video_pes.data, &mut sps, &mut pps, &mut video_samples);
    }
    if audio_pes.started && !audio_pes.data.is_empty() {
        flush_audio_pes(&audio_pes.data, &mut audio_carry, &mut audio_cfg, &mut audio_samples);
    }

    if video_samples.is_empty() {
        return Err("В TS-потоке не найдены H.264 видеокадры".to_string());
    }
    let sps = sps.ok_or_else(|| "В TS-потоке отсутствует H.264 SPS".to_string())?;
    let pps = pps.ok_or_else(|| "В TS-потоке отсутствует H.264 PPS".to_string())?;

    let (width, height) = parse_sps_dimensions(&sps).unwrap_or((1280, 720));
    let v_dur_ms_log = if video_samples.len() >= 2 {
        let span = video_samples.last().unwrap().dts.saturating_sub(video_samples.first().unwrap().dts);
        (span * 1000) / 90_000
    } else {
        0
    };
    let a_dur_ms_log = match audio_cfg.as_ref() {
        Some(cfg) if cfg.sample_rate > 0 => (audio_samples.len() as u64 * 1024 * 1000) / cfg.sample_rate as u64,
        _ => 0,
    };
    crate::debug_log(&format!(
        "[LainyTS] remux_ts_bytes pmt={:?} vpid={:?} apid={:?} v_samples={} a_samples={} a_cfg={} v_dur_ms={} a_dur_ms={} res={}x{}",
        pmt_pid,
        video_pid,
        audio_pid,
        video_samples.len(),
        audio_samples.len(),
        match audio_cfg.as_ref() {
            Some(c) => format!("aot={}/sr={}/ch={}", c.object_type, c.sample_rate, c.channel_cfg),
            None => "none".to_string(),
        },
        v_dur_ms_log,
        a_dur_ms_log,
        width,
        height
    ));
    build_mp4(&sps, &pps, width, height, &video_samples, audio_cfg.as_ref(), &audio_samples)
}

fn parse_pat(payload: &[u8], pusi: bool) -> Option<u16> {
    let mut off = 0usize;
    if pusi {
        if payload.is_empty() {
            return None;
        }
        off = 1 + payload[0] as usize;
    }
    if off + 8 > payload.len() {
        return None;
    }
    let sec = &payload[off..];
    if sec[0] != 0x00 {
        return None;
    }
    let sec_len = (((sec[1] & 0x0F) as usize) << 8) | (sec[2] as usize);
    let end = (3 + sec_len).saturating_sub(4).min(sec.len());
    let mut i = 8;
    while i + 4 <= end {
        let prog_num = ((sec[i] as u16) << 8) | (sec[i + 1] as u16);
        let pid = (((sec[i + 2] & 0x1F) as u16) << 8) | (sec[i + 3] as u16);
        if prog_num != 0 {
            return Some(pid);
        }
        i += 4;
    }
    None
}

fn parse_pmt(payload: &[u8], pusi: bool) -> (Option<u16>, Option<u16>) {
    let mut off = 0usize;
    if pusi {
        if payload.is_empty() {
            return (None, None);
        }
        off = 1 + payload[0] as usize;
    }
    if off + 12 > payload.len() {
        return (None, None);
    }
    let sec = &payload[off..];
    if sec[0] != 0x02 {
        return (None, None);
    }
    let sec_len = (((sec[1] & 0x0F) as usize) << 8) | (sec[2] as usize);
    let prog_info_len = (((sec[10] & 0x0F) as usize) << 8) | (sec[11] as usize);
    let end = (3 + sec_len).saturating_sub(4).min(sec.len());
    let mut i = 12 + prog_info_len;
    let mut video_pid = None;
    let mut audio_pid = None;
    while i + 5 <= end {
        let stream_type = sec[i];
        let elem_pid = (((sec[i + 1] & 0x1F) as u16) << 8) | (sec[i + 2] as u16);
        let es_info_len = (((sec[i + 3] & 0x0F) as usize) << 8) | (sec[i + 4] as usize);
        match stream_type {
            0x1B => video_pid = Some(elem_pid), // H.264 / AVC
            0x0F => audio_pid = Some(elem_pid), // AAC ADTS
            _ => {}
        }
        i += 5 + es_info_len;
    }
    (video_pid, audio_pid)
}

fn parse_pes_header(pes: &[u8]) -> Option<(usize, u64, u64)> {
    if pes.len() < 9 || pes[0] != 0 || pes[1] != 0 || pes[2] != 1 {
        return None;
    }
    let flags = pes[7];
    let hdr_len = pes[8] as usize;
    let payload_off = 9 + hdr_len;
    if payload_off > pes.len() {
        return None;
    }
    let mut pts = 0u64;
    let mut dts = 0u64;
    let pts_dts = (flags >> 6) & 0x03;
    if pts_dts >= 2 && pes.len() >= 14 {
        pts = read_ts_33(&pes[9..14]);
        dts = pts;
    }
    if pts_dts == 3 && pes.len() >= 19 {
        dts = read_ts_33(&pes[14..19]);
    }
    Some((payload_off, pts, dts))
}

fn read_ts_33(b: &[u8]) -> u64 {
    let hi = ((b[0] as u64) >> 1) & 0x07;
    let mid1 = ((b[1] as u64) << 7) | ((b[2] as u64) >> 1);
    let mid2 = ((b[3] as u64) << 7) | ((b[4] as u64) >> 1);
    (hi << 30) | (mid1 << 15) | mid2
}

fn split_annex_b_nals(data: &[u8]) -> Vec<&[u8]> {
    let mut starts: Vec<(usize, usize)> = Vec::new();
    let mut i = 0usize;
    let len = data.len();
    while i + 3 <= len {
        if data[i] == 0 && data[i + 1] == 0 {
            if data[i + 2] == 1 {
                starts.push((i, i + 3));
                i += 3;
                continue;
            }
            if i + 4 <= len && data[i + 2] == 0 && data[i + 3] == 1 {
                starts.push((i, i + 4));
                i += 4;
                continue;
            }
        }
        i += 1;
    }
    let mut nals = Vec::with_capacity(starts.len());
    for idx in 0..starts.len() {
        let (_, nal_start) = starts[idx];
        let nal_end = if idx + 1 < starts.len() {
            starts[idx + 1].0
        } else {
            len
        };
        if nal_end > nal_start {
            nals.push(&data[nal_start..nal_end]);
        }
    }
    nals
}

fn flush_video_pes(
    pes: &[u8],
    sps_out: &mut Option<Vec<u8>>,
    pps_out: &mut Option<Vec<u8>>,
    samples: &mut Vec<VideoSample>,
) {
    let Some((off, pts, dts)) = parse_pes_header(pes) else {
        return;
    };
    let nals = split_annex_b_nals(&pes[off..]);
    let mut sample_data = Vec::new();
    let mut has_vcl = false;
    let mut is_key = false;

    for nal in nals {
        if nal.is_empty() {
            continue;
        }
        let nal_type = nal[0] & 0x1F;
        match nal_type {
            7 => {
                if sps_out.is_none() {
                    *sps_out = Some(nal.to_vec());
                }
            }
            8 => {
                if pps_out.is_none() {
                    *pps_out = Some(nal.to_vec());
                }
            }
            9 => {} // AUD
            1..=5 => {
                has_vcl = true;
                if nal_type == 5 {
                    is_key = true;
                }
                let nlen = nal.len() as u32;
                sample_data.extend_from_slice(&nlen.to_be_bytes());
                sample_data.extend_from_slice(nal);
            }
            6 => {
                // SEI: keep only if desired; safe to include
                let nlen = nal.len() as u32;
                sample_data.extend_from_slice(&nlen.to_be_bytes());
                sample_data.extend_from_slice(nal);
            }
            _ => {}
        }
    }

    if has_vcl && !sample_data.is_empty() {
        samples.push(VideoSample {
            data: sample_data,
            pts,
            dts,
            is_keyframe: is_key,
        });
    }
}

fn flush_audio_pes(
    pes: &[u8],
    carry: &mut Vec<u8>,
    cfg_out: &mut Option<AudioConfig>,
    samples: &mut Vec<AudioSample>,
) {
    let Some((off, _pts, _dts)) = parse_pes_header(pes) else {
        return;
    };
    carry.extend_from_slice(&pes[off..]);
    let mut i = 0usize;
    while i + 7 <= carry.len() {
        if carry[i] != 0xFF || (carry[i + 1] & 0xF6) != 0xF0 {
            i += 1;
            continue;
        }
        let protection_absent = (carry[i + 1] & 0x01) != 0;
        let profile = ((carry[i + 2] >> 6) & 0x03) + 1;
        let sf_idx = (carry[i + 2] >> 2) & 0x0F;
        let chan_cfg = ((carry[i + 2] & 0x01) << 2) | ((carry[i + 3] >> 6) & 0x03);
        let frame_len = (((carry[i + 3] & 0x03) as usize) << 11)
            | ((carry[i + 4] as usize) << 3)
            | (((carry[i + 5] >> 5) & 0x07) as usize);
        let hdr_len = if protection_absent { 7 } else { 9 };
        if (sf_idx as usize) >= AAC_SAMPLE_RATES.len() || frame_len < hdr_len || frame_len > 8192 {
            i += 1;
            continue;
        }
        if i + frame_len > carry.len() {
            // Incomplete ADTS frame split across PES packets — keep remainder in carry
            break;
        }
        let sr = AAC_SAMPLE_RATES[sf_idx as usize];
        if cfg_out.is_none() {
            *cfg_out = Some(AudioConfig {
                object_type: profile,
                sample_rate_idx: sf_idx,
                channel_cfg: if chan_cfg == 0 { 2 } else { chan_cfg },
                sample_rate: sr,
            });
        }
        samples.push(AudioSample {
            data: carry[i + hdr_len..i + frame_len].to_vec(),
        });
        i += frame_len;
    }
    if i > 0 {
        carry.drain(..i);
    }
    if carry.len() > 64 * 1024 {
        carry.clear();
    }
}

struct BitReader<'a> {
    data: &'a [u8],
    bit_pos: usize,
}

impl<'a> BitReader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self { data, bit_pos: 0 }
    }

    fn read_bit(&mut self) -> Option<u32> {
        let byte_idx = self.bit_pos / 8;
        if byte_idx >= self.data.len() {
            return None;
        }
        let shift = 7 - (self.bit_pos % 8);
        self.bit_pos += 1;
        Some(((self.data[byte_idx] >> shift) & 1) as u32)
    }

    fn read_bits(&mut self, n: usize) -> Option<u32> {
        let mut val = 0u32;
        for _ in 0..n {
            val = (val << 1) | self.read_bit()?;
        }
        Some(val)
    }

    fn read_ue(&mut self) -> Option<u32> {
        let mut zeros = 0usize;
        while self.read_bit()? == 0 {
            zeros += 1;
            if zeros > 31 {
                return None;
            }
        }
        if zeros == 0 {
            return Some(0);
        }
        let suffix = self.read_bits(zeros)?;
        Some((1u32 << zeros) - 1 + suffix)
    }

    fn read_se(&mut self) -> Option<i32> {
        let v = self.read_ue()?;
        if v % 2 == 1 {
            Some(((v + 1) / 2) as i32)
        } else {
            Some(-((v / 2) as i32))
        }
    }
}

fn remove_emulation_prevention(nal: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(nal.len());
    let mut zeros = 0usize;
    for &b in nal {
        if zeros >= 2 && b == 0x03 {
            zeros = 0;
            continue;
        }
        out.push(b);
        if b == 0 {
            zeros += 1;
        } else {
            zeros = 0;
        }
    }
    out
}

fn parse_sps_dimensions(sps_nal: &[u8]) -> Option<(u32, u32)> {
    if sps_nal.len() < 4 {
        return None;
    }
    let rbsp = remove_emulation_prevention(&sps_nal[1..]);
    let mut r = BitReader::new(&rbsp);
    let profile_idc = r.read_bits(8)?;
    let _constraints = r.read_bits(8)?;
    let _level_idc = r.read_bits(8)?;
    let _sps_id = r.read_ue()?;

    let mut chroma_format_idc = 1u32;
    if matches!(
        profile_idc,
        100 | 110 | 122 | 244 | 44 | 83 | 86 | 118 | 128 | 138 | 139 | 134 | 135
    ) {
        chroma_format_idc = r.read_ue()?;
        if chroma_format_idc == 3 {
            let _separate_colour_plane = r.read_bit()?;
        }
        let _bit_depth_luma = r.read_ue()?;
        let _bit_depth_chroma = r.read_ue()?;
        let _qpprime = r.read_bit()?;
        let scaling_present = r.read_bit()?;
        if scaling_present == 1 {
            let count = if chroma_format_idc != 3 { 8 } else { 12 };
            for i in 0..count {
                if r.read_bit()? == 1 {
                    let size = if i < 6 { 16 } else { 64 };
                    let mut last_scale = 8i32;
                    let mut next_scale = 8i32;
                    for _ in 0..size {
                        if next_scale != 0 {
                            let delta = r.read_se()?;
                            next_scale = (last_scale + delta + 256) % 256;
                        }
                        if next_scale != 0 {
                            last_scale = next_scale;
                        }
                    }
                }
            }
        }
    }

    let _log2_max_frame_num = r.read_ue()?;
    let pic_order_cnt_type = r.read_ue()?;
    if pic_order_cnt_type == 0 {
        let _ = r.read_ue()?;
    } else if pic_order_cnt_type == 1 {
        let _ = r.read_bit()?;
        let _ = r.read_se()?;
        let _ = r.read_se()?;
        let num_ref = r.read_ue()?;
        for _ in 0..num_ref.min(256) {
            let _ = r.read_se()?;
        }
    }

    let _max_num_ref_frames = r.read_ue()?;
    let _gaps = r.read_bit()?;
    let pic_width_in_mbs_minus1 = r.read_ue()?;
    let pic_height_in_map_units_minus1 = r.read_ue()?;
    let frame_mbs_only_flag = r.read_bit()?;
    if frame_mbs_only_flag == 0 {
        let _ = r.read_bit()?;
    }
    let _direct_8x8 = r.read_bit()?;
    let frame_cropping_flag = r.read_bit()?;
    let (mut crop_l, mut crop_r, mut crop_t, mut crop_b) = (0u32, 0u32, 0u32, 0u32);
    if frame_cropping_flag == 1 {
        crop_l = r.read_ue()?;
        crop_r = r.read_ue()?;
        crop_t = r.read_ue()?;
        crop_b = r.read_ue()?;
    }
    let crop_unit_x = if chroma_format_idc == 0 {
        1
    } else if chroma_format_idc == 3 {
        1
    } else {
        2
    };
    let crop_unit_y = if chroma_format_idc == 0 || chroma_format_idc == 3 {
        2 - frame_mbs_only_flag
    } else {
        2 * (2 - frame_mbs_only_flag)
    };
    let width = ((pic_width_in_mbs_minus1 + 1) * 16).saturating_sub((crop_l + crop_r) * crop_unit_x);
    let height = ((2 - frame_mbs_only_flag) * (pic_height_in_map_units_minus1 + 1) * 16)
        .saturating_sub((crop_t + crop_b) * crop_unit_y);
    if width >= 16 && height >= 16 {
        Some((width, height))
    } else {
        None
    }
}

fn mp4_box(tag: &[u8; 4], payload: &[u8]) -> Vec<u8> {
    let total = (8 + payload.len()) as u32;
    let mut out = Vec::with_capacity(8 + payload.len());
    out.extend_from_slice(&total.to_be_bytes());
    out.extend_from_slice(tag);
    out.extend_from_slice(payload);
    out
}

fn full_box(tag: &[u8; 4], version: u8, flags: u32, payload: &[u8]) -> Vec<u8> {
    let mut inner = Vec::with_capacity(4 + payload.len());
    inner.push(version);
    let fb = flags.to_be_bytes();
    inner.extend_from_slice(&fb[1..4]);
    inner.extend_from_slice(payload);
    mp4_box(tag, &inner)
}

fn build_rle_u32(values: &[u32]) -> Vec<(u32, u32)> {
    let mut runs: Vec<(u32, u32)> = Vec::new();
    for &v in values {
        if let Some(last) = runs.last_mut() {
            if last.1 == v {
                last.0 += 1;
                continue;
            }
        }
        runs.push((1, v));
    }
    runs
}

fn build_rle_i32(values: &[i32]) -> Vec<(u32, i32)> {
    let mut runs: Vec<(u32, i32)> = Vec::new();
    for &v in values {
        if let Some(last) = runs.last_mut() {
            if last.1 == v {
                last.0 += 1;
                continue;
            }
        }
        runs.push((1, v));
    }
    runs
}

fn build_mp4(
    sps: &[u8],
    pps: &[u8],
    width: u32,
    height: u32,
    video_samples: &[VideoSample],
    audio_cfg: Option<&AudioConfig>,
    audio_samples: &[AudioSample],
) -> Result<Vec<u8>, String> {
    let video_timescale = 90_000u32;
    let mut v_deltas: Vec<u32> = Vec::with_capacity(video_samples.len());
    let mut v_cts: Vec<i32> = Vec::with_capacity(video_samples.len());
    let mut has_nonzero_cts = false;
    let mut default_v_delta = 3753u32; // ~23.976fps fallback
    for i in 0..video_samples.len() {
        let delta = if i + 1 < video_samples.len() {
            let d = video_samples[i + 1].dts.saturating_sub(video_samples[i].dts);
            if d > 0 && d < 90_000 {
                default_v_delta = d as u32;
                d as u32
            } else {
                default_v_delta
            }
        } else {
            default_v_delta
        };
        v_deltas.push(delta);
        let cts = video_samples[i].pts as i64 - video_samples[i].dts as i64;
        let cts_i32 = if cts.abs() > (video_timescale as i64 * 5) {
            0
        } else {
            cts.clamp(i32::MIN as i64, i32::MAX as i64) as i32
        };
        if cts_i32 != 0 {
            has_nonzero_cts = true;
        }
        v_cts.push(cts_i32);
    }
    let v_duration: u64 = v_deltas.iter().map(|&d| d as u64).sum();

    let has_audio = audio_cfg.is_some() && !audio_samples.is_empty();
    let (a_timescale, a_duration) = if let Some(cfg) = audio_cfg {
        if has_audio {
            (cfg.sample_rate, (audio_samples.len() as u64) * 1024)
        } else {
            (48000, 0)
        }
    } else {
        (48000, 0)
    };

    let movie_timescale = 1000u32;
    let v_dur_ms = (v_duration * 1000) / video_timescale as u64;
    let a_dur_ms = if has_audio {
        (a_duration * 1000) / (a_timescale as u64).max(1)
    } else {
        0
    };
    let movie_dur_ms = v_dur_ms.max(a_dur_ms);

    // Pre-build mdat payload with ~500 ms interleaved video/audio chunks so HTTP Range streaming
    // and Media Foundation / WebView2 decoders play both tracks smoothly without 100+ MB seeks.
    let mut v_chunk_offsets: Vec<u64> = Vec::new();
    let mut v_chunk_counts: Vec<u32> = Vec::new();
    let mut v_sizes: Vec<u32> = Vec::with_capacity(video_samples.len());
    let mut a_chunk_offsets: Vec<u64> = Vec::new();
    let mut a_chunk_counts: Vec<u32> = Vec::new();
    let mut a_sizes: Vec<u32> = Vec::with_capacity(audio_samples.len());
    let mut mdat_body = Vec::new();

    let mut v_idx = 0usize;
    let mut a_idx = 0usize;
    let mut v_time_ticks = 0u64;
    let mut a_time_samples = 0u64;
    const CHUNK_MS: u64 = 500;

    while v_idx < video_samples.len() || (has_audio && a_idx < audio_samples.len()) {
        let v_time_ms = (v_time_ticks * 1000) / video_timescale as u64;
        let a_time_ms = if has_audio {
            (a_time_samples * 1000) / (a_timescale as u64).max(1)
        } else {
            u64::MAX
        };
        let pick_video = !has_audio
            || a_idx >= audio_samples.len()
            || (v_idx < video_samples.len() && v_time_ms <= a_time_ms);

        if pick_video {
            let chunk_start_ms = v_time_ms;
            let chunk_off = mdat_body.len() as u64;
            let mut count = 0u32;
            while v_idx < video_samples.len() {
                let s = &video_samples[v_idx];
                v_sizes.push(s.data.len() as u32);
                mdat_body.extend_from_slice(&s.data);
                v_time_ticks += v_deltas[v_idx] as u64;
                v_idx += 1;
                count += 1;
                let cur_ms = (v_time_ticks * 1000) / video_timescale as u64;
                if cur_ms.saturating_sub(chunk_start_ms) >= CHUNK_MS {
                    break;
                }
            }
            if count > 0 {
                v_chunk_offsets.push(chunk_off);
                v_chunk_counts.push(count);
            }
        } else {
            let chunk_start_ms = a_time_ms;
            let chunk_off = mdat_body.len() as u64;
            let mut count = 0u32;
            while a_idx < audio_samples.len() {
                let s = &audio_samples[a_idx];
                a_sizes.push(s.data.len() as u32);
                mdat_body.extend_from_slice(&s.data);
                a_time_samples += 1024;
                a_idx += 1;
                count += 1;
                let cur_ms = (a_time_samples * 1000) / (a_timescale as u64).max(1);
                if cur_ms.saturating_sub(chunk_start_ms) >= CHUNK_MS {
                    break;
                }
            }
            if count > 0 {
                a_chunk_offsets.push(chunk_off);
                a_chunk_counts.push(count);
            }
        }
    }

    // ftyp
    let mut ftyp_payload = Vec::new();
    ftyp_payload.extend_from_slice(b"isom");
    ftyp_payload.extend_from_slice(&512u32.to_be_bytes());
    ftyp_payload.extend_from_slice(b"isom");
    ftyp_payload.extend_from_slice(b"iso2");
    ftyp_payload.extend_from_slice(b"avc1");
    ftyp_payload.extend_from_slice(b"mp41");
    let ftyp = mp4_box(b"ftyp", &ftyp_payload);

    let use_co64 = (mdat_body.len() as u64) > (u32::MAX as u64 - 16 * 1024 * 1024);

    // Helper to build moov with given base offset for mdat data
    let make_moov = |mdat_data_start: u64| -> Vec<u8> {
        let mut moov_inner = Vec::new();
        moov_inner.extend_from_slice(&build_mvhd(movie_timescale, movie_dur_ms, if has_audio { 3 } else { 2 }));
        moov_inner.extend_from_slice(&build_video_trak(
            1,
            width,
            height,
            movie_dur_ms,
            video_timescale,
            v_duration,
            sps,
            pps,
            video_samples,
            &v_deltas,
            if has_nonzero_cts { Some(&v_cts) } else { None },
            &v_sizes,
            &v_chunk_offsets,
            &v_chunk_counts,
            mdat_data_start,
            use_co64,
        ));
        if let Some(cfg) = audio_cfg {
            if has_audio {
                moov_inner.extend_from_slice(&build_audio_trak(
                    2,
                    a_dur_ms,
                    a_timescale,
                    a_duration,
                    cfg,
                    &a_sizes,
                    &a_chunk_offsets,
                    &a_chunk_counts,
                    mdat_data_start,
                    use_co64,
                ));
            }
        }
        mp4_box(b"moov", &moov_inner)
    };

    // Pass 1: measure moov size
    let moov_pass1 = make_moov(0);
    let mdat_header_len = if (mdat_body.len() as u64 + 8) > u32::MAX as u64 {
        16u64
    } else {
        8u64
    };
    let mdat_data_start = ftyp.len() as u64 + moov_pass1.len() as u64 + mdat_header_len;
    let moov = make_moov(mdat_data_start);

    let mut out = Vec::with_capacity(ftyp.len() + moov.len() + mdat_header_len as usize + mdat_body.len());
    out.extend_from_slice(&ftyp);
    out.extend_from_slice(&moov);
    if mdat_header_len == 16 {
        out.extend_from_slice(&1u32.to_be_bytes());
        out.extend_from_slice(b"mdat");
        out.extend_from_slice(&(mdat_body.len() as u64 + 16).to_be_bytes());
    } else {
        out.extend_from_slice(&((mdat_body.len() + 8) as u32).to_be_bytes());
        out.extend_from_slice(b"mdat");
    }
    out.extend_from_slice(&mdat_body);
    Ok(out)
}

fn build_mvhd(timescale: u32, duration: u64, next_track_id: u32) -> Vec<u8> {
    let mut p = Vec::new();
    p.extend_from_slice(&0u32.to_be_bytes()); // creation time
    p.extend_from_slice(&0u32.to_be_bytes()); // mod time
    p.extend_from_slice(&timescale.to_be_bytes());
    p.extend_from_slice(&(duration.min(u32::MAX as u64) as u32).to_be_bytes());
    p.extend_from_slice(&0x0001_0000u32.to_be_bytes()); // rate 1.0
    p.extend_from_slice(&0x0100u16.to_be_bytes()); // volume 1.0
    p.extend_from_slice(&[0u8; 10]); // reserved
    write_identity_matrix(&mut p);
    p.extend_from_slice(&[0u8; 24]); // pre_defined
    p.extend_from_slice(&next_track_id.to_be_bytes());
    full_box(b"mvhd", 0, 0, &p)
}

fn write_identity_matrix(out: &mut Vec<u8>) {
    let m: [u32; 9] = [0x0001_0000, 0, 0, 0, 0x0001_0000, 0, 0, 0, 0x4000_0000];
    for v in m {
        out.extend_from_slice(&v.to_be_bytes());
    }
}

fn build_tkhd(track_id: u32, duration_ms: u64, width: u32, height: u32, is_audio: bool) -> Vec<u8> {
    let mut p = Vec::new();
    p.extend_from_slice(&0u32.to_be_bytes()); // creation
    p.extend_from_slice(&0u32.to_be_bytes()); // mod
    p.extend_from_slice(&track_id.to_be_bytes());
    p.extend_from_slice(&0u32.to_be_bytes()); // reserved
    p.extend_from_slice(&(duration_ms.min(u32::MAX as u64) as u32).to_be_bytes());
    p.extend_from_slice(&[0u8; 8]); // reserved
    p.extend_from_slice(&0u16.to_be_bytes()); // layer
    p.extend_from_slice(&(if is_audio { 1u16 } else { 0u16 }).to_be_bytes()); // alt group
    p.extend_from_slice(&(if is_audio { 0x0100u16 } else { 0u16 }).to_be_bytes()); // volume
    p.extend_from_slice(&0u16.to_be_bytes()); // reserved
    write_identity_matrix(&mut p);
    p.extend_from_slice(&(width << 16).to_be_bytes());
    p.extend_from_slice(&(height << 16).to_be_bytes());
    full_box(b"tkhd", 0, 3, &p)
}

fn build_mdhd(timescale: u32, duration: u64) -> Vec<u8> {
    let mut p = Vec::new();
    p.extend_from_slice(&0u32.to_be_bytes());
    p.extend_from_slice(&0u32.to_be_bytes());
    p.extend_from_slice(&timescale.to_be_bytes());
    p.extend_from_slice(&(duration.min(u32::MAX as u64) as u32).to_be_bytes());
    p.extend_from_slice(&0x55C4u16.to_be_bytes()); // und
    p.extend_from_slice(&0u16.to_be_bytes());
    full_box(b"mdhd", 0, 0, &p)
}

fn build_hdlr(handler_type: &[u8; 4], name: &[u8]) -> Vec<u8> {
    let mut p = Vec::new();
    p.extend_from_slice(&0u32.to_be_bytes());
    p.extend_from_slice(handler_type);
    p.extend_from_slice(&[0u8; 12]);
    p.extend_from_slice(name);
    p.push(0);
    full_box(b"hdlr", 0, 0, &p)
}

fn build_dinf() -> Vec<u8> {
    let url = full_box(b"url ", 0, 1, &[]);
    let mut dref = Vec::new();
    dref.extend_from_slice(&1u32.to_be_bytes());
    dref.extend_from_slice(&url);
    mp4_box(b"dinf", &full_box(b"dref", 0, 0, &dref))
}

fn build_stts(deltas: &[u32]) -> Vec<u8> {
    let runs = build_rle_u32(deltas);
    let mut p = Vec::with_capacity(4 + runs.len() * 8);
    p.extend_from_slice(&(runs.len() as u32).to_be_bytes());
    for (count, delta) in runs {
        p.extend_from_slice(&count.to_be_bytes());
        p.extend_from_slice(&delta.to_be_bytes());
    }
    full_box(b"stts", 0, 0, &p)
}

fn build_ctts(cts: &[i32]) -> Vec<u8> {
    let runs = build_rle_i32(cts);
    let mut p = Vec::with_capacity(4 + runs.len() * 8);
    p.extend_from_slice(&(runs.len() as u32).to_be_bytes());
    for (count, offset) in runs {
        p.extend_from_slice(&count.to_be_bytes());
        p.extend_from_slice(&offset.to_be_bytes());
    }
    full_box(b"ctts", 1, 0, &p)
}

fn build_stss(keyframes: &[u32]) -> Vec<u8> {
    let mut p = Vec::with_capacity(4 + keyframes.len() * 4);
    p.extend_from_slice(&(keyframes.len() as u32).to_be_bytes());
    for k in keyframes {
        p.extend_from_slice(&k.to_be_bytes());
    }
    full_box(b"stss", 0, 0, &p)
}

fn build_stsc(chunk_sample_counts: &[u32]) -> Vec<u8> {
    let mut entries: Vec<(u32, u32)> = Vec::new();
    for (idx, &count) in chunk_sample_counts.iter().enumerate() {
        let first_chunk = (idx + 1) as u32;
        if entries.last().map(|&(_, prev)| prev) != Some(count) {
            entries.push((first_chunk, count));
        }
    }
    let mut p = Vec::with_capacity(4 + entries.len() * 12);
    p.extend_from_slice(&(entries.len() as u32).to_be_bytes());
    for (first_chunk, samples_per_chunk) in entries {
        p.extend_from_slice(&first_chunk.to_be_bytes());
        p.extend_from_slice(&samples_per_chunk.to_be_bytes());
        p.extend_from_slice(&1u32.to_be_bytes()); // sample desc index
    }
    full_box(b"stsc", 0, 0, &p)
}

fn build_stsz(sizes: &[u32]) -> Vec<u8> {
    let mut p = Vec::with_capacity(8 + sizes.len() * 4);
    p.extend_from_slice(&0u32.to_be_bytes()); // variable size
    p.extend_from_slice(&(sizes.len() as u32).to_be_bytes());
    for s in sizes {
        p.extend_from_slice(&s.to_be_bytes());
    }
    full_box(b"stsz", 0, 0, &p)
}

fn build_stco_or_co64(offsets: &[u64], base: u64, use_co64: bool) -> Vec<u8> {
    if use_co64 {
        let mut p = Vec::with_capacity(4 + offsets.len() * 8);
        p.extend_from_slice(&(offsets.len() as u32).to_be_bytes());
        for off in offsets {
            p.extend_from_slice(&(base + off).to_be_bytes());
        }
        full_box(b"co64", 0, 0, &p)
    } else {
        let mut p = Vec::with_capacity(4 + offsets.len() * 4);
        p.extend_from_slice(&(offsets.len() as u32).to_be_bytes());
        for off in offsets {
            p.extend_from_slice(&((base + off) as u32).to_be_bytes());
        }
        full_box(b"stco", 0, 0, &p)
    }
}

#[allow(clippy::too_many_arguments)]
fn build_video_trak(
    track_id: u32,
    width: u32,
    height: u32,
    duration_ms: u64,
    timescale: u32,
    duration: u64,
    sps: &[u8],
    pps: &[u8],
    samples: &[VideoSample],
    deltas: &[u32],
    cts: Option<&[i32]>,
    sizes: &[u32],
    chunk_offsets: &[u64],
    chunk_counts: &[u32],
    mdat_data_start: u64,
    use_co64: bool,
) -> Vec<u8> {
    let profile_idc = *sps.get(1).unwrap_or(&0x64);
    let mut avcc = Vec::new();
    avcc.push(1); // configurationVersion
    avcc.push(profile_idc); // AVCProfileIndication
    avcc.push(*sps.get(2).unwrap_or(&0x00)); // profile_compatibility
    avcc.push(*sps.get(3).unwrap_or(&0x28)); // AVCLevelIndication
    avcc.push(0xFF); // lengthSizeMinusOne = 3 (4 bytes)
    avcc.push(0xE1); // numOfSPS = 1
    avcc.extend_from_slice(&(sps.len() as u16).to_be_bytes());
    avcc.extend_from_slice(sps);
    avcc.push(1); // numOfPPS = 1
    avcc.extend_from_slice(&(pps.len() as u16).to_be_bytes());
    avcc.extend_from_slice(pps);
    if matches!(profile_idc, 100 | 110 | 122 | 144) {
        // ISO/IEC 14496-15 High Profile chroma/bit-depth extension (4:2:0, 8-bit)
        avcc.extend_from_slice(&[0xFC | 1, 0xF8, 0xF8, 0x00]);
    }
    let avcc_box = mp4_box(b"avcC", &avcc);

    let mut avc1 = Vec::new();
    avc1.extend_from_slice(&[0u8; 6]); // reserved
    avc1.extend_from_slice(&1u16.to_be_bytes()); // data_ref_idx
    avc1.extend_from_slice(&[0u8; 16]); // pre_defined + reserved
    avc1.extend_from_slice(&(width as u16).to_be_bytes());
    avc1.extend_from_slice(&(height as u16).to_be_bytes());
    avc1.extend_from_slice(&0x0048_0000u32.to_be_bytes()); // horiz res 72dpi
    avc1.extend_from_slice(&0x0048_0000u32.to_be_bytes()); // vert res 72dpi
    avc1.extend_from_slice(&0u32.to_be_bytes());
    avc1.extend_from_slice(&1u16.to_be_bytes()); // frame count
    avc1.extend_from_slice(&[0u8; 32]); // compressorname
    avc1.extend_from_slice(&0x0018u16.to_be_bytes()); // depth
    avc1.extend_from_slice(&0xFFFFu16.to_be_bytes()); // pre_defined -1
    avc1.extend_from_slice(&avcc_box);
    let avc1_box = mp4_box(b"avc1", &avc1);

    let mut stsd = Vec::new();
    stsd.extend_from_slice(&1u32.to_be_bytes());
    stsd.extend_from_slice(&avc1_box);
    let stsd_box = full_box(b"stsd", 0, 0, &stsd);

    let keyframes: Vec<u32> = samples
        .iter()
        .enumerate()
        .filter_map(|(i, s)| s.is_keyframe.then_some((i + 1) as u32))
        .collect();

    let mut stbl = Vec::new();
    stbl.extend_from_slice(&stsd_box);
    stbl.extend_from_slice(&build_stts(deltas));
    if let Some(c) = cts {
        stbl.extend_from_slice(&build_ctts(c));
    }
    if !keyframes.is_empty() {
        stbl.extend_from_slice(&build_stss(&keyframes));
    }
    stbl.extend_from_slice(&build_stsc(chunk_counts));
    stbl.extend_from_slice(&build_stsz(sizes));
    stbl.extend_from_slice(&build_stco_or_co64(chunk_offsets, mdat_data_start, use_co64));
    let stbl_box = mp4_box(b"stbl", &stbl);

    let vmhd = full_box(b"vmhd", 0, 1, &[0u8; 8]);
    let mut minf = Vec::new();
    minf.extend_from_slice(&vmhd);
    minf.extend_from_slice(&build_dinf());
    minf.extend_from_slice(&stbl_box);
    let minf_box = mp4_box(b"minf", &minf);

    let mut mdia = Vec::new();
    mdia.extend_from_slice(&build_mdhd(timescale, duration));
    mdia.extend_from_slice(&build_hdlr(b"vide", b"VideoHandler"));
    mdia.extend_from_slice(&minf_box);
    let mdia_box = mp4_box(b"mdia", &mdia);

    let mut trak = Vec::new();
    trak.extend_from_slice(&build_tkhd(track_id, duration_ms, width, height, false));
    trak.extend_from_slice(&mdia_box);
    mp4_box(b"trak", &trak)
}

#[allow(clippy::too_many_arguments)]
fn build_audio_trak(
    track_id: u32,
    duration_ms: u64,
    timescale: u32,
    duration: u64,
    cfg: &AudioConfig,
    sizes: &[u32],
    chunk_offsets: &[u64],
    chunk_counts: &[u32],
    mdat_data_start: u64,
    use_co64: bool,
) -> Vec<u8> {
    let asc0 = (cfg.object_type << 3) | ((cfg.sample_rate_idx >> 1) & 0x07);
    let asc1 = ((cfg.sample_rate_idx & 0x01) << 7) | ((cfg.channel_cfg & 0x0F) << 3);

    let esds_payload: [u8; 27] = [
        0x03, 25, 0x00, 0x02, 0x00, // ES_Descriptor
        0x04, 17, 0x40, 0x15, 0x00, 0x00, 0x00, // DecoderConfigDescriptor (AAC-LC)
        0x00, 0x01, 0xF4, 0x00, // maxBitrate 128000
        0x00, 0x01, 0xF4, 0x00, // avgBitrate 128000
        0x05, 2, asc0, asc1, // DecoderSpecificInfo (AudioSpecificConfig)
        0x06, 1, 0x02, // SLConfigDescriptor
    ];
    let esds_box = full_box(b"esds", 0, 0, &esds_payload);

    let mut mp4a = Vec::new();
    mp4a.extend_from_slice(&[0u8; 6]);
    mp4a.extend_from_slice(&1u16.to_be_bytes());
    mp4a.extend_from_slice(&[0u8; 8]);
    mp4a.extend_from_slice(&(cfg.channel_cfg as u16).to_be_bytes());
    mp4a.extend_from_slice(&16u16.to_be_bytes()); // sample size
    mp4a.extend_from_slice(&[0u8; 4]); // pre_defined + reserved
    mp4a.extend_from_slice(&(cfg.sample_rate.min(65535) << 16).to_be_bytes());
    mp4a.extend_from_slice(&esds_box);
    let mp4a_box = mp4_box(b"mp4a", &mp4a);

    let mut stsd = Vec::new();
    stsd.extend_from_slice(&1u32.to_be_bytes());
    stsd.extend_from_slice(&mp4a_box);
    let stsd_box = full_box(b"stsd", 0, 0, &stsd);

    let deltas = vec![1024u32; sizes.len()];
    let mut stbl = Vec::new();
    stbl.extend_from_slice(&stsd_box);
    stbl.extend_from_slice(&build_stts(&deltas));
    stbl.extend_from_slice(&build_stsc(chunk_counts));
    stbl.extend_from_slice(&build_stsz(sizes));
    stbl.extend_from_slice(&build_stco_or_co64(chunk_offsets, mdat_data_start, use_co64));
    let stbl_box = mp4_box(b"stbl", &stbl);

    let smhd = full_box(b"smhd", 0, 0, &[0u8; 4]);
    let mut minf = Vec::new();
    minf.extend_from_slice(&smhd);
    minf.extend_from_slice(&build_dinf());
    minf.extend_from_slice(&stbl_box);
    let minf_box = mp4_box(b"minf", &minf);

    let mut mdia = Vec::new();
    mdia.extend_from_slice(&build_mdhd(timescale, duration));
    mdia.extend_from_slice(&build_hdlr(b"soun", b"SoundHandler"));
    mdia.extend_from_slice(&minf_box);
    let mdia_box = mp4_box(b"mdia", &mdia);

    let mut trak = Vec::new();
    trak.extend_from_slice(&build_tkhd(track_id, duration_ms, 0, 0, true));
    trak.extend_from_slice(&mdia_box);
    mp4_box(b"trak", &trak)
}

#[derive(Debug, Clone)]
pub struct Mp4TrackStats {
    pub handler: [u8; 4],
    pub timescale: u32,
    pub duration: u64,
    pub duration_sec: f64,
    pub sample_count: u32,
    pub total_bytes: u64,
    pub bitrate_bps: u64,
    pub channels: u16,
    pub sample_rate: u32,
    pub has_esds: bool,
}

fn read_be_u16(b: &[u8], off: usize) -> Option<u16> {
    let s = b.get(off..off + 2)?;
    Some(u16::from_be_bytes([s[0], s[1]]))
}

fn read_be_u32(b: &[u8], off: usize) -> Option<u32> {
    let s = b.get(off..off + 4)?;
    Some(u32::from_be_bytes([s[0], s[1], s[2], s[3]]))
}

fn read_be_u64(b: &[u8], off: usize) -> Option<u64> {
    let s = b.get(off..off + 8)?;
    Some(u64::from_be_bytes([s[0], s[1], s[2], s[3], s[4], s[5], s[6], s[7]]))
}

fn iter_mp4_boxes(data: &[u8], mut f: impl FnMut([u8; 4], &[u8])) {
    let mut off = 0usize;
    while off + 8 <= data.len() {
        let size32 = u32::from_be_bytes([data[off], data[off + 1], data[off + 2], data[off + 3]]) as u64;
        let tag = [data[off + 4], data[off + 5], data[off + 6], data[off + 7]];
        let (box_size, hdr_len) = if size32 == 1 {
            if off + 16 > data.len() {
                break;
            }
            let sz64 = read_be_u64(data, off + 8).unwrap_or(0);
            (sz64, 16usize)
        } else if size32 == 0 {
            ((data.len() - off) as u64, 8usize)
        } else {
            (size32, 8usize)
        };
        if box_size < hdr_len as u64 {
            break;
        }
        let end = (off as u64).saturating_add(box_size).min(data.len() as u64) as usize;
        if end < off + hdr_len {
            break;
        }
        f(tag, &data[off + hdr_len..end]);
        off = end;
    }
}

fn parse_mp4_trak_stats(trak_payload: &[u8]) -> Option<Mp4TrackStats> {
    let mut stats = Mp4TrackStats {
        handler: [0; 4],
        timescale: 0,
        duration: 0,
        duration_sec: 0.0,
        sample_count: 0,
        total_bytes: 0,
        bitrate_bps: 0,
        channels: 0,
        sample_rate: 0,
        has_esds: false,
    };

    iter_mp4_boxes(trak_payload, |tag, payload| {
        if &tag == b"mdia" {
            iter_mp4_boxes(payload, |mtag, mp| match &mtag {
                b"mdhd" => {
                    if let Some(&ver) = mp.first() {
                        if ver == 1 && mp.len() >= 32 {
                            stats.timescale = read_be_u32(mp, 20).unwrap_or(0);
                            stats.duration = read_be_u64(mp, 24).unwrap_or(0);
                        } else if ver == 0 && mp.len() >= 20 {
                            stats.timescale = read_be_u32(mp, 12).unwrap_or(0);
                            stats.duration = read_be_u32(mp, 16).unwrap_or(0) as u64;
                        }
                    }
                }
                b"hdlr" => {
                    if mp.len() >= 12 {
                        stats.handler = [mp[8], mp[9], mp[10], mp[11]];
                    }
                }
                b"minf" => {
                    iter_mp4_boxes(mp, |ntag, np| {
                        if &ntag == b"stbl" {
                            iter_mp4_boxes(np, |stag, sp| match &stag {
                                b"stsz" => {
                                    if sp.len() >= 12 {
                                        let uniform = read_be_u32(sp, 4).unwrap_or(0);
                                        let count = read_be_u32(sp, 8).unwrap_or(0);
                                        stats.sample_count = count;
                                        if uniform > 0 {
                                            stats.total_bytes = uniform as u64 * count as u64;
                                        } else {
                                            let mut sum = 0u64;
                                            let avail = (sp.len() - 12) / 4;
                                            let take = (count as usize).min(avail);
                                            for idx in 0..take {
                                                sum = sum.saturating_add(
                                                    read_be_u32(sp, 12 + idx * 4).unwrap_or(0) as u64,
                                                );
                                            }
                                            stats.total_bytes = sum;
                                        }
                                    }
                                }
                                b"stsd" => {
                                    if sp.len() >= 8 {
                                        iter_mp4_boxes(&sp[8..], |entry_tag, ep| {
                                            if &entry_tag == b"mp4a" && ep.len() >= 28 {
                                                stats.channels = read_be_u16(ep, 16).unwrap_or(0);
                                                let sr_fp = read_be_u32(ep, 24).unwrap_or(0);
                                                stats.sample_rate = sr_fp >> 16;
                                                if ep.len() > 28 {
                                                    iter_mp4_boxes(&ep[28..], |ctag, _| {
                                                        if &ctag == b"esds" {
                                                            stats.has_esds = true;
                                                        }
                                                    });
                                                }
                                            }
                                        });
                                    }
                                }
                                _ => {}
                            });
                        }
                    });
                }
                _ => {}
            });
        }
    });

    if stats.timescale > 0 {
        stats.duration_sec = stats.duration as f64 / stats.timescale as f64;
        if stats.duration_sec > 0.01 {
            stats.bitrate_bps = ((stats.total_bytes as f64 * 8.0) / stats.duration_sec) as u64;
        }
    }
    if stats.handler == [0; 4] {
        None
    } else {
        Some(stats)
    }
}

pub fn inspect_mp4_file(path: &Path) -> Result<Vec<Mp4TrackStats>, String> {
    use std::io::{Seek, SeekFrom};
    let mut f = File::open(path).map_err(|e| format!("open mp4 failed: {e}"))?;
    let file_len = f.metadata().map_err(|e| format!("stat mp4 failed: {e}"))?.len();
    let mut pos = 0u64;
    let mut hdr = [0u8; 8];
    let mut moov_bytes: Option<Vec<u8>> = None;

    while pos + 8 <= file_len {
        f.seek(SeekFrom::Start(pos)).map_err(|e| e.to_string())?;
        if f.read_exact(&mut hdr).is_err() {
            break;
        }
        let sz32 = u32::from_be_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]) as u64;
        let tag = [hdr[4], hdr[5], hdr[6], hdr[7]];
        let (box_size, hdr_len) = if sz32 == 1 {
            let mut ext = [0u8; 8];
            if f.read_exact(&mut ext).is_err() {
                break;
            }
            (u64::from_be_bytes(ext), 16u64)
        } else if sz32 == 0 {
            (file_len - pos, 8u64)
        } else {
            (sz32, 8u64)
        };
        if box_size < hdr_len || pos + box_size > file_len {
            break;
        }
        if &tag == b"moov" {
            let payload_len = (box_size - hdr_len).min(64 * 1024 * 1024) as usize;
            let mut buf = vec![0u8; payload_len];
            f.read_exact(&mut buf).map_err(|e| format!("read moov failed: {e}"))?;
            moov_bytes = Some(buf);
            break;
        }
        pos += box_size;
    }

    let moov = moov_bytes.ok_or_else(|| "MP4 не содержит бокс moov".to_string())?;
    let mut tracks = Vec::new();
    iter_mp4_boxes(&moov, |tag, payload| {
        if &tag == b"trak" {
            if let Some(st) = parse_mp4_trak_stats(payload) {
                tracks.push(st);
            }
        }
    });
    Ok(tracks)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_valid_mp4_boxes() {
        let sps = vec![0x67, 0x64, 0x00, 0x1F, 0xAC, 0xD9, 0x40, 0x50, 0x05, 0xBB, 0x01, 0x10];
        let pps = vec![0x68, 0xEB, 0xE3, 0xCB, 0x22, 0xC0];
        let vs = vec![VideoSample {
            data: vec![0, 0, 0, 2, 0x65, 0x88],
            pts: 3753,
            dts: 0,
            is_keyframe: true,
        }];
        let mp4 = build_mp4(&sps, &pps, 1280, 720, &vs, None, &[]).expect("mp4 build");
        assert!(mp4.len() > 64);
        assert_eq!(&mp4[4..8], b"ftyp");
        assert!(mp4.windows(4).any(|w| w == b"moov"));
        assert!(mp4.windows(4).any(|w| w == b"mdat"));
        assert!(mp4.windows(4).any(|w| w == b"avcC"));
    }

    #[test]
    fn rejects_empty_ts() {
        assert!(remux_ts_bytes(&[]).is_err());
    }

    fn make_ts_packet(pid: u16, pusi: bool, payload: &[u8]) -> Vec<u8> {
        let mut pkt = vec![0xFFu8; TS_PACKET_SIZE];
        pkt[0] = 0x47;
        pkt[1] = (if pusi { 0x40 } else { 0x00 }) | (((pid >> 8) as u8) & 0x1F);
        pkt[2] = (pid & 0xFF) as u8;
        let max_payload = TS_PACKET_SIZE - 4;
        if payload.len() < max_payload {
            let af_total = max_payload - payload.len();
            pkt[3] = 0x30; // adaptation + payload
            pkt[4] = (af_total - 1) as u8;
            if af_total > 1 {
                pkt[5] = 0x00;
            }
            pkt[4 + af_total..].copy_from_slice(payload);
        } else {
            pkt[3] = 0x10;
            pkt[4..].copy_from_slice(&payload[..max_payload]);
        }
        pkt
    }

    fn make_pes_with_pts(stream_id: u8, pts: u64, payload: &[u8]) -> Vec<u8> {
        let mut pes = vec![0x00, 0x00, 0x01, stream_id, 0x00, 0x00, 0x80, 0x80, 0x05];
        pes.push(0x21 | ((((pts >> 30) & 0x07) as u8) << 1));
        pes.push(((pts >> 22) & 0xFF) as u8);
        pes.push(0x01 | ((((pts >> 15) & 0x7F) as u8) << 1));
        pes.push(((pts >> 7) & 0xFF) as u8);
        pes.push(0x01 | (((pts & 0x7F) as u8) << 1));
        pes.extend_from_slice(payload);
        pes
    }

    #[test]
    fn remuxes_interleaved_h264_and_split_adts_aac() {
        let mut ts = Vec::new();
        // PAT -> PMT PID 0x1000
        let pat = [
            0x00, // pointer field
            0x00, 0xB0, 0x0D, 0x00, 0x01, 0xC1, 0x00, 0x00, // table header
            0x00, 0x01, 0xF0, 0x00, // prog 1 -> PID 0x1000
            0x00, 0x00, 0x00, 0x00, // dummy CRC
        ];
        ts.extend_from_slice(&make_ts_packet(0x0000, true, &pat));

        // PMT -> video 0x1B on PID 0x100, ADTS AAC 0x0F on PID 0x101
        let pmt = [
            0x00, // pointer field
            0x02, 0xB0, 0x17, 0x00, 0x01, 0xC1, 0x00, 0x00,
            0xE1, 0x00, 0xF0, 0x00,
            0x1B, 0xE1, 0x00, 0xF0, 0x00, // H.264 PID 0x100
            0x0F, 0xE1, 0x01, 0xF0, 0x00, // ADTS AAC PID 0x101
            0x00, 0x00, 0x00, 0x00, // dummy CRC
        ];
        ts.extend_from_slice(&make_ts_packet(0x1000, true, &pmt));

        // H.264 video PES (SPS + PPS + IDR)
        let mut v_es = Vec::new();
        v_es.extend_from_slice(&[0, 0, 0, 1, 0x67, 0x64, 0x00, 0x1F, 0xAC, 0xD9, 0x40, 0x50, 0x05, 0xBB, 0x01, 0x10]);
        v_es.extend_from_slice(&[0, 0, 0, 1, 0x68, 0xEB, 0xE3, 0xCB, 0x22, 0xC0]);
        v_es.extend_from_slice(&[0, 0, 0, 1, 0x65, 0x88, 0x84, 0x21, 0xA0]);
        ts.extend_from_slice(&make_ts_packet(0x0100, true, &make_pes_with_pts(0xE0, 0, &v_es)));
        ts.extend_from_slice(&make_ts_packet(0x0100, true, &make_pes_with_pts(0xE0, 3753, &[0, 0, 0, 1, 0x41, 0x9A, 0x01])));

        // ADTS AAC-LC 44.1 kHz stereo frame (total len = 16 bytes) split across two PES packets
        let mut adts_frame = vec![0xFF, 0xF1, 0x50, 0x80, 0x02, 0x1F, 0xFC];
        adts_frame.extend_from_slice(&[0x21, 0x11, 0x45, 0x00, 0x14, 0x50, 0x01, 0x46, 0xFE]);
        assert_eq!(adts_frame.len(), 16);
        ts.extend_from_slice(&make_ts_packet(0x0101, true, &make_pes_with_pts(0xC0, 0, &adts_frame[..10])));
        ts.extend_from_slice(&make_ts_packet(0x0101, true, &make_pes_with_pts(0xC0, 2090, &adts_frame[10..])));
        // Trailing PES trigger to flush second PES
        ts.extend_from_slice(&make_ts_packet(0x0101, true, &make_pes_with_pts(0xC0, 4180, &adts_frame)));

        let mp4 = remux_ts_bytes(&ts).expect("remux ts -> mp4");
        assert_eq!(&mp4[4..8], b"ftyp");
        assert!(mp4.windows(4).any(|w| w == b"moov"));
        assert!(mp4.windows(4).any(|w| w == b"vide"));
        assert!(mp4.windows(4).any(|w| w == b"avcC"));
        assert!(mp4.windows(4).any(|w| w == b"soun"));
        assert!(mp4.windows(4).any(|w| w == b"mp4a"));
        assert!(mp4.windows(4).any(|w| w == b"esds"));
        // AudioSpecificConfig for AAC-LC (2), 44.1 kHz (idx 4), stereo (2) = [0x12, 0x10]
        assert!(mp4.windows(2).any(|w| w == [0x12, 0x10]));
        assert!(mp4.windows(4).any(|w| w == b"mdat"));

        let tmp_path = std::env::temp_dir().join("lainy_ts_to_mp4_inspect_test.mp4");
        std::fs::write(&tmp_path, &mp4).expect("write temp mp4");
        let stats = inspect_mp4_file(&tmp_path).expect("inspect mp4");
        let _ = std::fs::remove_file(&tmp_path);
        let v = stats.iter().find(|t| &t.handler == b"vide").expect("video track");
        let a = stats.iter().find(|t| &t.handler == b"soun").expect("audio track");
        assert_eq!(v.sample_count, 2);
        assert!(v.total_bytes > 0);
        assert_eq!(a.sample_count, 2);
        assert!(a.total_bytes > 0);
        assert_eq!(a.sample_rate, 44100);
        assert_eq!(a.channels, 2);
        assert!(a.has_esds);
    }
}
