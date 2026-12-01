import os
import struct
import sys

PAGE = 16384
PT_LOAD = 1
PT_GNU_RELRO = 0x6474e552

def align_down(x, a):
    return x - (x % a)

def align_up(x, a):
    return (x + a - 1) // a * a

def parse_elf(path):
    with open(path, 'rb') as f:
        data = f.read()
    if len(data) < 64:
        return None
    if data[:4] != b'\x7fELF':
        return None
    ei_class = data[4]
    if ei_class == 2:  # ELF64
        is64 = True
        # header: e_phoff @32 (8), e_phentsize @54 (2), e_phnum @56 (2)
        e_phoff = struct.unpack_from('<Q', data, 32)[0]
        e_phentsize = struct.unpack_from('<H', data, 54)[0]
        e_phnum = struct.unpack_from('<H', data, 56)[0]
        # phdr layout
        # p_type u32 @0, p_flags u32 @4, p_offset u64 @8, p_vaddr u64 @16,
        # p_paddr u64 @24, p_filesz u64 @32, p_memsz u64 @40, p_align u64 @48
    elif ei_class == 1:  # ELF32
        is64 = False
        e_phoff = struct.unpack_from('<I', data, 28)[0]
        e_phentsize = struct.unpack_from('<H', data, 42)[0]
        e_phnum = struct.unpack_from('<H', data, 44)[0]
        # phdr layout
        # p_type u32 @0, p_offset u32 @4, p_vaddr u32 @8, p_paddr u32 @12,
        # p_filesz u32 @16, p_memsz u32 @20, p_flags u32 @24, p_align u32 @28
    else:
        return None

    phdrs = []
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        if is64:
            p_type = struct.unpack_from('<I', data, off)[0]
            p_flags = struct.unpack_from('<I', data, off + 4)[0]
            p_offset = struct.unpack_from('<Q', data, off + 8)[0]
            p_vaddr = struct.unpack_from('<Q', data, off + 16)[0]
            p_filesz = struct.unpack_from('<Q', data, off + 32)[0]
            p_memsz = struct.unpack_from('<Q', data, off + 40)[0]
            p_align = struct.unpack_from('<Q', data, off + 48)[0]
        else:
            p_type = struct.unpack_from('<I', data, off)[0]
            p_offset = struct.unpack_from('<I', data, off + 4)[0]
            p_vaddr = struct.unpack_from('<I', data, off + 8)[0]
            p_filesz = struct.unpack_from('<I', data, off + 16)[0]
            p_memsz = struct.unpack_from('<I', data, off + 20)[0]
            p_flags = struct.unpack_from('<I', data, off + 24)[0]
            p_align = struct.unpack_from('<I', data, off + 28)[0]
        phdrs.append({
            'type': p_type, 'flags': p_flags, 'offset': p_offset,
            'vaddr': p_vaddr, 'filesz': p_filesz, 'memsz': p_memsz,
            'align': p_align,
        })
    return {'is64': is64, 'phdrs': phdrs}

def check(path):
    info = parse_elf(path)
    if info is None:
        return None
    loads = [p for p in info['phdrs'] if p['type'] == PT_LOAD]
    relro = [p for p in info['phdrs'] if p['type'] == PT_GNU_RELRO]
    problems = []

    # 1. Every LOAD segment must be 16KB congruent (vaddr % 16K == offset % 16K)
    for p in loads:
        if (p['vaddr'] % PAGE) != (p['offset'] % PAGE):
            problems.append(f"LOAD vaddr=0x{p['vaddr']:x} offset=0x{p['offset']:x} not 16KB-congruent")

    if relro:
        r = relro[0]
        relro_start = r['vaddr']
        relro_end = r['vaddr'] + r['memsz']
        relro_page_start = align_down(relro_start, PAGE)
        relro_page_end = align_up(relro_end, PAGE)
        # find the LOAD segment that hosts RELRO (page-granularity, like bionic)
        host = None
        for p in loads:
            seg_page_start = align_down(p['vaddr'], PAGE)
            seg_page_end = align_up(p['vaddr'] + p['memsz'], PAGE)
            if seg_page_start <= relro_page_start and relro_page_end <= seg_page_end:
                host = p
                break
        if host is not None:
            seg_start = host['vaddr']
            seg_end = host['vaddr'] + host['memsz']
            seg_page_start = align_down(seg_start, PAGE)
            seg_page_end = align_up(seg_end, PAGE)
            is_suffix = (relro_page_start == seg_page_start and relro_page_end == seg_page_end)
            relro_end_aligned = (relro_end % PAGE == 0)
            if not is_suffix and not relro_end_aligned:
                problems.append(
                    f"RELRO not a suffix AND end 0x{relro_end:x} not 16KB-aligned "
                    f"(host LOAD 0x{seg_start:x}-0x{seg_end:x})"
                )
        else:
            problems.append(
                f"RELRO 0x{relro_start:x}-0x{relro_end:x} not fully contained by any LOAD segment")
    return problems

def main():
    roots = sys.argv[1:] or ['.']
    so_files = []
    for root in roots:
        for dirpath, _, filenames in os.walk(root):
            for fn in filenames:
                if fn.endswith('.so'):
                    so_files.append(os.path.join(dirpath, fn))
    so_files.sort()

    bad = 0
    for f in so_files:
        problems = check(f)
        if problems is None:
            print(f"[SKIP ] {f}")
            continue
        if problems:
            bad += 1
            print(f"[FAIL ] {f}")
            for p in problems:
                print(f"         - {p}")
        else:
            print(f"[OK   ] {f}")
    print(f"\nTotal: {len(so_files)} .so files, {bad} with 16KB-alignment issues.")

if __name__ == '__main__':
    main()
