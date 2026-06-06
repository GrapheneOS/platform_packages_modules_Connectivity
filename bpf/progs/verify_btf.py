# Copyright (C) 2026 The Android Open Source Project
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

import json
import subprocess
import sys

if __name__ == '__main__':
  if len(sys.argv) < 3:
    sys.stderr.write(f'Usage: {sys.argv[0]} <bpftool> <bpf.o> [...]\n')
    sys.exit(1)

  bpftool = sys.argv[1]
  bpf_files = sys.argv[2:]

  for bpf_file in bpf_files:
    try:
      result = subprocess.run(
          [bpftool, 'btf', 'dump', 'file', bpf_file, '--json'],
          check=True,
          capture_output=True,
          text=True
      )
      output = result.stdout
    except subprocess.CalledProcessError as e:
      sys.stderr.write(f'Failed to run bpftool on {bpf_file}\n')
      sys.exit(1)

    data = json.loads(output)
    types = data['types']

    for t in types:
      name = t['name']
      kind = t['kind']
      # Kernels 5.10 and older reject BTF if there is a DATASEC with vlen=0. See b/441436401
      if kind == 'DATASEC' and t['vlen'] == 0:
        sys.stderr.write(
            f'{bpf_file} has BTF information that fails to be loaded\n'
            f'BTF loading will fail on kernels <= 5.10: '
            f'{name} is a DATASEC with vlen=0. See b/441436401\n'
        )
        sys.exit(1)

      # Kernels 5.10 and older reject BTF if an identifier name contains a dot.
      # VAR names with dots (e.g. from static variables in functions) are converted
      # to STRUCT members on 4.19, which are then rejected.
      # FUNC names with dots (e.g. compiler-generated symbols) are rejected on 5.10.
      if kind in ('VAR', 'FUNC') and '.' in name:
        sys.stderr.write(
            f'{bpf_file} has BTF information that fails to be loaded\n'
            f'BTF loading will fail on kernels <= 5.10: '
            f'{kind} "{name}" contains ".". See b/442710894\n'
        )
        sys.exit(1)

