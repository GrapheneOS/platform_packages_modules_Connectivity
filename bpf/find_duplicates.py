#!/usr/bin/python3

import re

api_levels = {
    'S':       3100,
    'T':       3300,
    'U':       3400,
    'V':       3500,
    '25Q2':    3600,
    '25Q4':    3610,
    '26Q2':    3700,
    '26Q3':    3710,
    '26Q4':    3720,
    '27Q1':    3722,
    '27Q2':    3800,
    '28Q2':    3900,
    'MAXAPI': 65536,
    'MINAPI':  3300, # Default in netd.c is T
}

kernel_versions = {
    '4_9':     (4 << 24) + ( 9 << 16) +  0,
    '4_14':    (4 << 24) + (14 << 16) +  0,
    '4_19':    (4 << 24) + (19 << 16) +  0,
    '5_4':     (5 << 24) + ( 4 << 16) +  0,
    '5_10':    (5 << 24) + (10 << 16) +  0,
    '5_15':    (5 << 24) + (15 << 16) +  0,
    '6_1':     (6 << 24) + ( 1 << 16) +  0,
    '6_6':     (6 << 24) + ( 6 << 16) +  0,
    '6_12':    (6 << 24) + (12 << 16) +  0,
    '6_12_75': (6 << 24) + (12 << 16) + 75,
    '6_18':    (6 << 24) + (18 << 16) +  0,
    '7_3':     (7 << 24) + ( 3 << 16) +  0,
    'INF':     0xFFFFFFFF,
}

# Supported combinations from the table in netd.c
valid_combinations = [
                                                                          ('28Q2', '6_6'), ('28Q2', '6_12'), ('28Q2', '6_12_75'), ('28Q2', '6_18'), ('28Q2', '7_3'),
                                                         ('27Q2', '6_1'), ('27Q2', '6_6'), ('27Q2', '6_12'), ('27Q2', '6_12_75'), ('27Q2', '6_18'), ('27Q2', '7_3'),
                                       ('26Q3', '5_15'), ('26Q3', '6_1'), ('26Q3', '6_6'), ('26Q3', '6_12'), ('26Q3', '6_12_75'), ('26Q3', '6_18'),
                     ('26Q2', '5_10'), ('26Q2', '5_15'), ('26Q2', '6_1'), ('26Q2', '6_6'), ('26Q2', '6_12'), ('26Q2', '6_12_75'), ('26Q2', '6_18'),
                     ('25Q4', '5_10'), ('25Q4', '5_15'), ('25Q4', '6_1'), ('25Q4', '6_6'), ('25Q4', '6_12'), ('25Q4', '6_12_75'), ('25Q4', '6_18'),
    ('25Q2', '5_4'), ('25Q2', '5_10'), ('25Q2', '5_15'), ('25Q2', '6_1'), ('25Q2', '6_6'), ('25Q2', '6_12'), ('25Q2', '6_12_75'),

                                  ('V', '4_19'), ('V', '5_4' ), ('V', '5_10'), ('V', '5_15'), ('V', '6_1' ), ('V', '6_6' ),
                   ('U', '4_14'), ('U', '4_19'), ('U', '5_4' ), ('U', '5_10'), ('U', '5_15'), ('U', '6_1' ),
    ('T', '4_9' ), ('T', '4_14'), ('T', '4_19'), ('T', '5_4' ), ('T', '5_10'), ('T', '5_15'),
    ('S', '4_9' ), ('S', '4_14'), ('S', '4_19'), ('S', '5_4' ), ('S', '5_10'),
]

# Map names to values for combinations
valid_points = []
for api_name, kver_name in valid_combinations:
    if api_name in api_levels and kver_name in kernel_versions:
        valid_points.append((api_levels[api_name], kernel_versions[kver_name]))

class Prog:
    def __init__(self, type, name, min_kv, max_kv, min_api, max_api, pindir, line_num):
        self.type = type
        self.name = name
        self.min_kv = kernel_versions.get(min_kv, min_kv)
        self.max_kv = kernel_versions.get(max_kv, max_kv)
        self.min_api = api_levels.get(min_api, min_api)
        self.max_api = api_levels.get(max_api, max_api)
        self.pindir = pindir
        self.line_num = line_num
        self.raw = f"{type}/{name} KV[{min_kv}, {max_kv}] API[{min_api}, {max_api}] @ {line_num}"

        self.valid = True
        if any(isinstance(val, str) for val in [self.min_kv, self.max_kv, self.min_api, self.max_api]):
            self.valid = False

    def overlaps(self, other):
        if not self.valid or not other.valid:
            return False
        if self.type != other.type or self.name != other.name or self.pindir != other.pindir:
            return False

        kv_overlap = max(self.min_kv, other.min_kv) < min(self.max_kv, other.max_kv)
        api_overlap = max(self.min_api, other.min_api) < min(self.max_api, other.max_api)

        if kv_overlap and api_overlap:
            # Check if any valid combination is in the intersection
            min_kv_int = max(self.min_kv, other.min_kv)
            max_kv_int = min(self.max_kv, other.max_kv)
            min_api_int = max(self.min_api, other.min_api)
            max_api_int = min(self.max_api, other.max_api)

            for api_val, kver_val in valid_points:
                if min_kv_int <= kver_val < max_kv_int and min_api_int <= api_val < max_api_int:
                    return True
        return False

progs = []

with open('progs/netd.c', 'r') as f:
    lines = f.readlines()

for i, line in enumerate(lines):
    if line.strip().startswith("#define"):
        continue

    # DEFINE_NETD_BPF_PROG_RANGES(TYPE, NAME, minKV, maxKV, min_api, max_api)
    m = re.search(r'DEFINE_NETD_BPF_PROG_RANGES\s*\(\s*(\w+)\s*,\s*(\w+)\s*,\s*(\w+)\s*,\s*(\w+)\s*,\s*(\w+)\s*,\s*(\w+)\s*\)', line)
    if m:
        progs.append(Prog(m.group(1), m.group(2), m.group(3), m.group(4), m.group(5), m.group(6), "netd_readonly", i+1))
        continue

    # DEFINE_NETD_T_BPF_PROG_KVER_RANGE(TYPE, NAME, minKV, maxKV)
    m = re.search(r'DEFINE_NETD_T_BPF_PROG_KVER_RANGE\s*\(\s*(\w+)\s*,\s*(\w+)\s*,\s*(\w+)\s*,\s*(\w+)\s*\)', line)
    if m:
        progs.append(Prog(m.group(1), m.group(2), m.group(3), m.group(4), 'T', 'MAXAPI', "netd_readonly", i+1))
        continue

    # DEFINE_NETD_T_BPF_PROG_KVER(TYPE, NAME, minKV)
    m = re.search(r'DEFINE_NETD_T_BPF_PROG_KVER\s*\(\s*(\w+)\s*,\s*(\w+)\s*,\s*(\w+)\s*\)', line)
    if m:
        progs.append(Prog(m.group(1), m.group(2), m.group(3), 'INF', 'T', 'MAXAPI', "netd_readonly", i+1))
        continue

    # DEFINE_SYS_BPF_PROG_KVER_RANGE(TYPE, NAME, minKV, maxKV)
    m = re.search(r'DEFINE_SYS_BPF_PROG_KVER_RANGE\s*\(\s*(\w+)\s*,\s*(\w+)\s*,\s*(\w+)\s*,\s*(\w+)\s*\)', line)
    if m:
        progs.append(Prog(m.group(1), m.group(2), m.group(3), m.group(4), 'MINAPI', 'MAXAPI', "net_shared", i+1))
        continue

    # DEFINE_SYS_BPF_PROG_KVER(TYPE, NAME, minKV)
    m = re.search(r'DEFINE_SYS_BPF_PROG_KVER\s*\(\s*(\w+)\s*,\s*(\w+)\s*,\s*(\w+)\s*\)', line)
    if m:
        progs.append(Prog(m.group(1), m.group(2), m.group(3), 'INF', 'MINAPI', 'MAXAPI', "net_shared", i+1))
        continue

    # DEFINE_SYS_BPF_PROG(TYPE, NAME)
    m = re.search(r'DEFINE_SYS_BPF_PROG\s*\(\s*(\w+)\s*,\s*(\w+)\s*\)', line)
    if m:
        progs.append(Prog(m.group(1), m.group(2), '4_9', 'INF', 'MINAPI', 'MAXAPI', "net_shared", i+1))
        continue

    # DEFINE_XTBPF_PROG_KVER_RANGE(TYPE, NAME, minKV, maxKV)
    m = re.search(r'DEFINE_XTBPF_PROG_KVER_RANGE\s*\(\s*(\w+)\s*,\s*(\w+)\s*,\s*(\w+)\s*,\s*(\w+)\s*\)', line)
    if m:
        progs.append(Prog(m.group(1), m.group(2), m.group(3), m.group(4), 'MINAPI', 'MAXAPI', "netd_shared", i+1))
        continue

    # DEFINE_XTBPF_PROG_KVER(TYPE, NAME, minKV)
    m = re.search(r'DEFINE_XTBPF_PROG_KVER\s*\(\s*(\w+)\s*,\s*(\w+)\s*,\s*(\w+)\s*\)', line)
    if m:
        progs.append(Prog(m.group(1), m.group(2), m.group(3), 'INF', 'MINAPI', 'MAXAPI', "netd_shared", i+1))
        continue

    # DEFINE_XTBPF_PROG(TYPE, NAME)
    m = re.search(r'DEFINE_XTBPF_PROG\s*\(\s*(\w+)\s*,\s*(\w+)\s*\)', line)
    if m:
        progs.append(Prog(m.group(1), m.group(2), '4_9', 'INF', 'MINAPI', 'MAXAPI', "netd_shared", i+1))
        continue

for i in range(len(progs)):
    print(f"PROG: {progs[i].raw}")

for i in range(len(progs)):
    for j in range(i + 1, len(progs)):
        if progs[i].overlaps(progs[j]):
            print(f"Duplicate found:\n  {progs[i].raw}\n  {progs[j].raw}")
