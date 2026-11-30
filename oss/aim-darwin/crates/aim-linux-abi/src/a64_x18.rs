//! Virtualize ordinary AArch64 uses of the Darwin-reserved register x18.
//!
//! Only decoded GPR operand fields are substituted. SIMD register numbers,
//! immediate bits and the x31 encodings (SP or ZR) aren't interchangeable
//! with general-purpose register numbers.

use crate::a64::{self, SP, slot};

const RD: u32 = 1 << 0;
const RN: u32 = 1 << 5;
const RA: u32 = 1 << 10;
const RM: u32 = 1 << 16;
const REGISTER: u32 = 18;

#[derive(Clone, Copy)]
enum Relocation {
    None,
    Adr,
    Literal,
    Conditional(u32),
    Unsupported,
}

#[derive(Clone, Copy)]
struct Operands {
    read: u32,
    write: u32,
    sp_fields: u32,
    relocation: Relocation,
}

impl Operands {
    const fn new(read: u32, write: u32) -> Self {
        Self {
            read,
            write,
            sp_fields: 0,
            relocation: Relocation::None,
        }
    }

    const fn sp(mut self, fields: u32) -> Self {
        self.sp_fields = fields;
        self
    }

    const fn relocate(mut self, relocation: Relocation) -> Self {
        self.relocation = relocation;
        self
    }
}

fn operands(w: u32) -> Option<Operands> {
    let op0 = (w >> 25) & 15;
    let bit = |n: u32| (w >> n) & 1 != 0;
    let s = bit(29);
    if op0 & 0b1110 == 0b1000 {
        let opc = (w >> 29) & 3;
        let (sf, n) = (bit(31), bit(22));
        return Some(match (w >> 23) & 7 {
            0 | 1 => Operands::new(0, RD).relocate(Relocation::Adr),
            2 => Operands::new(RN, RD).sp(RN | if s { 0 } else { RD }),
            // ADDG/SUBG. These may trap when memory tagging is unavailable.
            3 if sf && !s && !n => Operands::new(RN, RD)
                .sp(RN | RD)
                .relocate(Relocation::Unsupported),
            4 if sf || !n => Operands::new(RN, RD).sp(if opc == 3 { 0 } else { RD }),
            5 if opc != 1 && (sf || !bit(22)) => Operands::new(if opc == 3 { RD } else { 0 }, RD),
            6 if sf == n && opc != 3 => Operands::new(RN | if opc == 1 { RD } else { 0 }, RD),
            7 if sf == n => Operands::new(RN | RM, RD),
            _ => return None,
        });
    }
    if op0 & 0b1110 == 0b1010 {
        let branch = w & 0x7e00_0000;
        if branch == 0x3400_0000 {
            return Some(Operands::new(RD, 0).relocate(Relocation::Conditional(19)));
        }
        if branch == 0x3600_0000 {
            return Some(Operands::new(RD, 0).relocate(Relocation::Conditional(14)));
        }
        if w & 0xfe00_0000 == 0xd600_0000 {
            // BR, BLR and RET need a guest-context resume to restore all
            // scratch registers before transferring to an arbitrary address.
            return Some(
                Operands::new(RN | if bit(11) { RD } else { 0 }, 0)
                    .relocate(Relocation::Unsupported),
            );
        }
        if w & 0xffc0_0000 == 0xd500_0000 {
            // The known host-owned registers are dispatched by a64 first.
            return Some(
                (if bit(21) {
                    Operands::new(0, RD)
                } else {
                    Operands::new(RD, 0)
                })
                .relocate(Relocation::Unsupported),
            );
        }
        return None;
    }
    if op0 & 0b0101 == 0b0100 {
        let simd = bit(26);
        let load = bit(22);
        let opc = (w >> 22) & 3;
        let class = (w >> 27) & 7;
        return Some(match class {
            3 if !bit(24) && !simd && (w >> 30) != 3 => {
                Operands::new(0, RD).relocate(Relocation::Literal)
            }
            5 => {
                let values = if simd { 0 } else { RD | RA };
                Operands::new(
                    RN | if load { 0 } else { values },
                    (if load { values } else { 0 }) | if bit(23) { RN } else { 0 },
                )
                .sp(RN)
            }
            1 if (w >> 24) & 7 == 0 && !simd => {
                let pair = bit(21);
                let ordered = bit(23);
                let compare_swap = ordered && pair;
                let values = RD | if pair && !ordered { RA } else { 0 };
                let read = RN
                    | if !load || compare_swap { values } else { 0 }
                    | if compare_swap { RM } else { 0 };
                let write = (if load && !compare_swap { values } else { 0 })
                    | if (!ordered && !load) || compare_swap {
                        RM
                    } else {
                        0
                    };
                // A spill between exclusive accesses cannot promise progress.
                let regs = Operands::new(read, write).sp(RN);
                if ordered && !pair {
                    regs
                } else {
                    regs.relocate(Relocation::Unsupported)
                }
            }
            1 if (w >> 24) & 6 == 4 && simd => {
                // SIMD structure loads/stores name no GPR other than base
                // and, for register post-indexing, the increment.
                let post = bit(23);
                Operands::new(RN | if post { RM } else { 0 }, if post { RN } else { 0 }).sp(RN)
            }
            7 => {
                let mode = (w >> 10) & 3;
                if !bit(24) && bit(21) && mode == 0 && !simd {
                    // LSE read/modify/write, including SWP. LDAPR uses Rs=31.
                    return Some(Operands::new(RN | RM, RD).sp(RN));
                }
                let value = if simd || ((w >> 30) == 3 && opc == 2) {
                    0
                } else {
                    RD
                };
                let load = opc != 0;
                let mut regs = Operands::new(
                    RN | if load { 0 } else { value },
                    if load { value } else { 0 },
                )
                .sp(RN);
                if !bit(24) {
                    if bit(21) {
                        if mode == 2 {
                            regs.read |= RM;
                        } else {
                            // Pointer-authenticating load.
                            regs.write |= if bit(11) { RN } else { 0 };
                            regs.relocation = Relocation::Unsupported;
                        }
                    } else if mode & 1 != 0 {
                        regs.write |= RN;
                    }
                }
                regs
            }
            _ => return None,
        });
    }
    if op0 & 0b0111 == 0b0101 {
        if !bit(28) {
            // Logical and add/subtract shifted-register forms don't name
            // SP. Only the add/subtract extended-register form does.
            let extended = bit(24) && bit(21);
            return Some(Operands::new(RN | RM, RD).sp(if extended {
                RN | if s { 0 } else { RD }
            } else {
                0
            }));
        }
        return Some(match w & 0x1fe0_0000 {
            0x1a00_0000 if (w >> 10) & 63 == 0 => Operands::new(RN | RM, RD), // ADC/SBC
            0x1a40_0000 => Operands::new(RN | if bit(11) { 0 } else { RM }, 0), // CCMP
            0x1a80_0000 => Operands::new(RN | RM, RD),                        // CSEL
            0x1ac0_0000 if !bit(30) => Operands::new(RN | RM, RD),            // two-source
            0x1ac0_0000 if (w >> 16) & 31 <= 1 => Operands::new(RN, RD),      // one-source
            _ if w & 0x1f00_0000 == 0x1b00_0000 => Operands::new(RN | RM | RA, RD),
            _ => return None,
        });
    }
    if op0 & 0b0111 == 0b0111 {
        // Integer/FP conversion and moves between scalar GPRs and SIMD.
        if w & 0x5f20_fc00 == 0x1e20_0000 {
            return Some(match (w >> 16) & 7 {
                2 | 3 | 7 => Operands::new(RN, 0),
                _ => Operands::new(0, RD),
            });
        }
        if w & 0xbfe0_8400 == 0x0e00_0400 && !bit(29) {
            return match (w >> 11) & 15 {
                1 | 3 => Some(Operands::new(RN, 0)), // DUP/INS
                5 | 7 => Some(Operands::new(0, RD)), // SMOV/UMOV
                _ => None,
            };
        }
    }
    None
}

fn fields(mut mask: u32, mut visit: impl FnMut(u32)) {
    while mask != 0 {
        let shift = mask.trailing_zeros();
        visit(shift);
        mask &= mask - 1;
    }
}

fn matching_fields(word: u32, mask: u32, register: u32) -> u32 {
    let mut result = 0;
    fields(mask, |shift| {
        if (word >> shift) & 31 == register {
            result |= 1 << shift;
        }
    });
    result
}

pub(crate) fn uses_x18(word: u32) -> bool {
    operands(word).is_some_and(|ops| matching_fields(word, ops.read | ops.write, REGISTER) != 0)
}

fn substitute(word: u32, mask: u32, register: u32) -> u32 {
    let mut out = word;
    fields(mask, |shift| {
        out = (out & !(31 << shift)) | (register << shift);
    });
    out
}

fn signed(value: u32, width: u32) -> i64 {
    (((value << (32 - width)) as i32) >> (32 - width)) as i64
}

fn add_immediate(rd: u32, rn: u32, bytes: u32) -> u32 {
    0x9100_0000 | (bytes << 10) | (rn << 5) | rd
}

/// Compute a nearby PC-relative target without introducing an absolute
/// pointer into the AOT translation cache.
fn address(out: &mut Vec<u32>, at: u64, target: u64, rd: u32) -> Option<()> {
    let pc = at.wrapping_add(out.len() as u64 * 4);
    let pages = ((target & !4095).wrapping_sub(pc & !4095) as i64) >> 12;
    if !(-(1 << 20)..(1 << 20)).contains(&pages) {
        return None;
    }
    let imm = pages as u32 & 0x1f_ffff;
    out.push(0x9000_0000 | ((imm & 3) << 29) | ((imm >> 2) << 5) | rd);
    if target & 4095 != 0 {
        out.push(add_immediate(rd, rd, target as u32 & 4095));
    }
    Some(())
}

fn branch(out: &mut Vec<u32>, at: u64, target: u64) -> Option<()> {
    out.push(a64::encode_b(
        at.wrapping_add(out.len() as u64 * 4),
        target,
    )?);
    Some(())
}

/// Emit a position-independent stub including its branch back to the
/// original instruction stream. Return None for a form the emitter cannot
/// represent or for an out-of-range branch.
pub(crate) fn stub(word: u32, at: u64, site: u64) -> Option<Vec<u32>> {
    let ops = operands(word)?;
    let x18 = matching_fields(word, ops.read | ops.write, REGISTER);
    let sp = matching_fields(word, ops.sp_fields, SP);
    if x18 == 0 || sp & ops.write != 0 || matches!(ops.relocation, Relocation::Unsupported) {
        return None;
    }
    let mut busy = 0u32;
    fields(ops.read | ops.write, |shift| {
        busy |= 1 << ((word >> shift) & 31)
    });
    let mut available = (0..18).rev().filter(|reg| busy & (1 << reg) == 0);
    let tsd = available.next()?;
    let value = available.next()?;
    let original_sp = available.next()?;
    let frame = if sp == 0 { 16 } else { 32 };
    let mut out = vec![a64::stp_pre(tsd, value, SP, -frame)];
    if sp != 0 {
        out.push(a64::str_uimm(original_sp, SP, 16));
        out.push(add_immediate(original_sp, SP, frame as u32));
    }
    out.push(a64::MRS_TPIDRRO_EL0 | tsd);
    if ops.read & x18 != 0 {
        out.push(a64::ldr_uimm(value, tsd, slot::SCS));
    }
    let rewritten = substitute(substitute(word, x18, value), sp, original_sp);
    let restore = |out: &mut Vec<u32>| {
        if sp != 0 {
            out.push(a64::ldr_uimm(original_sp, SP, 16));
        }
        out.push(a64::ldp_post(tsd, value, SP, frame));
    };
    match ops.relocation {
        Relocation::None => out.push(rewritten),
        Relocation::Adr => {
            let imm = signed(((word >> 5) & 0x7ffff) << 2 | ((word >> 29) & 3), 21);
            let target = if word >> 31 == 0 {
                site.wrapping_add_signed(imm)
            } else {
                (site & !4095).wrapping_add_signed(imm << 12)
            };
            address(&mut out, at, target, value)?;
        }
        Relocation::Literal => {
            let target = site.wrapping_add_signed(signed((word >> 5) & 0x7ffff, 19) << 2);
            address(&mut out, at, target, value)?;
            let load = match word >> 30 {
                0 => 0xb940_0000, // LDR Wt
                1 => 0xf940_0000, // LDR Xt
                2 => 0xb980_0000, // LDRSW Xt
                _ => return None,
            };
            out.push(load | (value << 5) | value);
        }
        Relocation::Conditional(bits) => {
            let mask = (1 << bits) - 1;
            let target = site.wrapping_add_signed(signed((word >> 5) & mask, bits) << 2);
            let condition = out.len();
            out.push(0);
            restore(&mut out);
            branch(&mut out, at, site.wrapping_add(4))?;
            out[condition] = (rewritten & !(mask << 5)) | ((out.len() - condition) as u32) << 5;
            restore(&mut out);
            branch(&mut out, at, target)?;
            return Some(out);
        }
        Relocation::Unsupported => return None,
    }
    if ops.write & x18 != 0 {
        out.push(a64::str_uimm(value, tsd, slot::SCS));
    }
    restore(&mut out);
    branch(&mut out, at, site.wrapping_add(4))?;
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    const SITE: u64 = 0x2000_101c;
    const STUB: u64 = 0x2022_0000;

    #[test]
    fn only_general_register_operands_are_rewritten() {
        for w in [
            0x387e_6a45, // ldrb w5, [x18, x30]
            0xb872_6ad0, // ldr  w16, [x22, x18]
            0xb857_03b2, // ldur w18, [x29, #-0x90]
            0xb940_13f2, // ldr  w18, [sp, #0x10]
            0x296a_4ba4, // ldp  w4, w18, [x29, #-0xb0]
            0x4c00_825a, // st2  {v26.16b, v27.16b}, [x18]
            0x1b12_ac84, // msub w4, w4, w18, w11
            0xf2d1_1f12, // movk x18, #0x88f8, lsl #32
        ] {
            assert!(uses_x18(w), "{w:#010x}");
            assert!(stub(w, STUB, SITE).is_some(), "{w:#010x}");
        }
        for w in [
            0x9100_4841, // add x1, x2, #18
            0xb940_4820, // ldr w0, [x1, #72]
            0x4c00_8232, // st2 {v18.16b, v19.16b}, [x17]
            0x1400_0012, // b #72
        ] {
            assert!(!uses_x18(w), "{w:#010x}");
        }
        let w = 0x387e_6a45;
        let emitted = stub(w, STUB, SITE).unwrap();
        assert_eq!(emitted[3], 0x387e_6a05); // ldrb w5, [x16, x30]
    }

    #[test]
    fn sp_read_observes_sp_before_the_spill() {
        let emitted = stub(0xb940_13f2, STUB, SITE).unwrap();
        let frame = 32;
        assert_eq!(emitted[0], a64::stp_pre(17, 16, SP, -frame));
        assert_eq!(emitted[2], add_immediate(15, SP, frame as u32));
        assert_eq!(emitted[4], 0xb940_11f0); // ldr w16, [x15, #0x10]
        assert_eq!(emitted[5], a64::str_uimm(16, 17, slot::SCS));
        assert_eq!(emitted[7], a64::ldp_post(17, 16, SP, frame));
    }

    #[test]
    fn preserves_both_targets_of_pc_relative_conditionals() {
        for (word, bits, displacement) in [
            (0xb400_0092, 19, 16),  // cbz x18, +16
            (0xb67f_ffb2, 14, -12), // tbz x18, #47, -12
        ] {
            let mask = (1 << bits) - 1;
            let emitted = stub(word, STUB, SITE).unwrap();
            let taken = 3 + ((emitted[3] >> 5) & mask) as usize;
            assert_eq!(taken, 6);
            assert_eq!(emitted[4], emitted[taken]); // restore on both paths
            assert_eq!(emitted[5], a64::encode_b(STUB + 20, SITE + 4).unwrap());
            assert_eq!(
                emitted[taken + 1],
                a64::encode_b(STUB + 28, SITE.wrapping_add_signed(displacement)).unwrap()
            );
        }
    }

    #[test]
    fn pc_relative_data_loads_address_the_original_location() {
        let adr = stub(0x1000_0032, STUB, SITE).unwrap(); // adr x18, +4
        let adrp = stub(0xf0ff_fff2, STUB, SITE).unwrap(); // adrp x18, -4096
        let literal = stub(0x9800_0132, STUB, SITE).unwrap(); // ldrsw x18, +36
        let page = |insn: u32| {
            let imm = ((insn >> 5) & 0x7ffff) << 2 | ((insn >> 29) & 3);
            (STUB & !4095).wrapping_add_signed(signed(imm, 21) << 12)
        };
        let imm12 = |insn: u32| u64::from((insn >> 10) & 4095);
        assert_eq!(page(adr[2]) + imm12(adr[3]), SITE + 4);
        assert_eq!(page(adrp[2]), (SITE & !4095) - 4096);
        assert_eq!(page(literal[2]) + imm12(literal[3]), SITE + 36);
        assert_eq!(literal[4], 0xb980_0210); // ldrsw x16, [x16]
    }

    #[test]
    fn unsupported_instruction_forms_are_not_silently_translated() {
        for w in [
            0xd61f_0240, // br x18
            0xf840_87f2, // ldr x18, [sp], #8
            0x8b32_63ff, // add sp, sp, x18
        ] {
            assert!(uses_x18(w), "{w:#010x}");
            assert!(stub(w, STUB, SITE).is_none(), "{w:#010x}");
        }
    }
}
