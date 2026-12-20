# -*- coding: utf-8 -*-
"""Regenerate assets/s9/deploy.json (+ S9AUTO.BIN / S9CORE.BIN) for DarkRoom's deploy wizard.

Provenance:
  * State-8 step tables, blobs, state table come from 01_state8_base (kit.s9mod.installflow /
    blockfnv / tramp + archive/state8 + build/card/S9PERS.BIN + build/_flashprobe.py).
  * S9AUTO.BIN / S9CORE.BIN come from the LUMIX_S9_BT_Flash_DevKit sd_root.

Environment variables (or edit the defaults below):
  S9_STATE8_BASE  path to 01_state8_base
  S9_DEVKIT       path to LUMIX_S9_BT_Flash_DevKit
  S9_ASSETS_OUT   output directory (default: <repo>/assets/s9)

Every step image is cross-checked against the archive bins (sha256 + FNV + pin) before writing.
"""
import base64, hashlib, importlib.util, json, os, struct, sys

S8 = os.environ.get('S9_STATE8_BASE', r'D:\OneDrive\文档\MiniMax\固件研究\lumix_s9_mod_combo_preview_0.1\01_state8_base')
DEVKIT = os.environ.get('S9_DEVKIT', r'D:\OneDrive\文档\MiniMax\固件研究\_inbox\LUMIX_S9_BT_Flash_DevKit_20261217\LUMIX_S9_BT_Flash_DevKit')
HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.environ.get('S9_ASSETS_OUT', os.path.join(HERE, 'assets', 's9'))
sys.path.insert(0, S8)
os.makedirs(ASSETS, exist_ok=True)

from kit.s9mod import blockfnv, card, core, flash, installflow  # noqa: E402

spec = importlib.util.spec_from_file_location('_flashprobe', os.path.join(S8, 'build', '_flashprobe.py'))
fp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fp)

STAGE_SRC, STAGE_BACK = 0x11F502A80, 0x11F502C80
FNV_LO, FNV_HI = 0x11F503000, 0x11F503200


def b64(b): return base64.b64encode(b).decode('ascii')
def sha(b): return hashlib.sha256(b).hexdigest()


pers = open(os.path.join(S8, 'build', 'card', 'S9PERS.BIN'), 'rb').read()
magic, mlen, mfnv, mtag = struct.unpack('<IIII', pers[:16])
calc = 0x811C9DC5
for byte in pers[16:16 + mlen]:
    calc = ((calc ^ byte) * 0x01000193) & 0xFFFFFFFF
assert magic == 0x31433953 and mtag == 0x210 and mlen == len(pers) - 16 and mfnv == calc
assert len(pers) % 8 == 0

flpr_body = card.assemble(fp.source())
flpr = flpr_body + b'\x00' * ((8 - len(flpr_body) % 8) % 8)

fread_body = blockfnv.build_bytes()
assert len(fread_body) == 312
assert sha(fread_body) == 'e7dbcff779ec4748f4952a2d7b40e4653db913384dde7073a7aa88a95a1919ed'
fread = fread_body + b'\x00' * ((8 - len(fread_body) % 8) % 8)


def step_obj(e):
    assert len(e.pages) == 1 and e.pages[0].length == 0x200 and e.pages[0].index == 0
    img = bytes(e.pages[0].data)
    assert len(img) == 512 and core.fnv1a32(img) == e.mirror_fnv and sha(img) == e.mirror_sha256
    return {
        'name': e.name, 'kind': e.kind, 'number': e.number, 'step_id': e.step_id,
        'sector_index': e.sector_index, 'address': e.address,
        'state_before': e.state_before, 'state_after': e.state_after,
        'sha256': e.mirror_sha256, 'fnv': e.mirror_fnv, 'image': b64(img),
    }


inst_entries = installflow.install_plan(stage_src=STAGE_SRC)
inst = [step_obj(e) for e in inst_entries]
un_entries = installflow.uninstall_plan(8, stage_src=STAGE_SRC)
uninst = [step_obj(e) for e in un_entries]
assert [s['name'] for s in inst] == ['install-1', 'install-2', 'install-3', 'install-4',
                                     'install-5', 'install-6', 'install-7', 'update-1']
assert [s['name'] for s in uninst] == ['revert-1', 'restore-1', 'restore-2', 'restore-3',
                                       'restore-4', 'restore-5', 'restore-6', 'restore-7']

arch = os.path.join(S8, 'archive', 'state8')
arch_steps = {x['name']: x for x in json.load(open(os.path.join(arch, 'patch', 'flash_steps.json'), 'r', encoding='utf-8'))['steps']}
arch_rest = {x['name']: x for x in json.load(open(os.path.join(arch, 'patch', 'restore_plan.json'), 'r', encoding='utf-8'))['steps']}
for s in inst:
    row = arch_steps[s['name']]
    raw = open(os.path.join(arch, row['mirror_bin']), 'rb').read()
    assert raw == base64.b64decode(s['image']), s['name']
    assert row['mirror_sha256'] == s['sha256'] and int(row['mirror_pin'], 16) == s['fnv']
for s in uninst:
    row = arch_rest[s['name']]
    raw = open(os.path.join(arch, row['restores_bin']), 'rb').read()
    assert raw == base64.b64decode(s['image']), s['name']
    assert row['mirror_sha256'] == s['sha256'] and int(row['mirror_pin'], 16) == s['fnv']

stable = json.load(open(os.path.join(arch, 'data', 'state_table.json'), 'r', encoding='utf-8'))
states = [{'state': row['state'], 'fnv': [int(v) & 0xFFFFFFFF for v in row['fnv_int']]} for row in stable['states']]
for row in states:
    assert row['fnv'] == list(flash.expected_triplet(row['state']))

sd = os.path.join(DEVKIT, 'features', 'osd_menu', 'flash_demo', 'sd_root')
auto = open(os.path.join(sd, 'S9AUTO.BIN'), 'rb').read()
coreb = open(os.path.join(sd, 'S9CORE.BIN'), 'rb').read()

doc = {
    'schema': 's9deploy/1',
    'const': {
        'model': 'DC-S9', 'firmware': '0210',
        'ram_lo': core.RAM_WINDOW_LO, 'ram_hi': core.RAM_WINDOW_HI,
        'load': fp.LOAD, 'target': fp.TARGET,
        'tramp_witness': fp.TRAMP_WITNESS, 'module_receipt': fp.MODULE_RECEIPT, 'module_ctx': fp.MODULE_CTX,
        'hole_lo': fp.HOLE_LO, 'hole_hi': fp.HOLE_HI,
        'fnv_lo': FNV_LO, 'fnv_hi': FNV_HI,
        'stage_src': STAGE_SRC, 'stage_back': STAGE_BACK,
        'state': 0x11E5AAA00, 'witness': 0x11E5AA800, 'pagebuf': 0x11E5AA400,
        'pointer': 0x11F60B908, 'pointer_stock': core.POINTER_STOCK_WORD,
        'blocks': [int(x) for x in core.PERSISTENT_BLOCKS],
        'block_size': int(core.PERSISTENT_BLOCK_SIZE), 'chunk': int(blockfnv.CHUNK_BYTES),
        'page': 512, 'sectors': [int(x) for x in installflow.sector_list()],
        'st_ok': 0x53394E50, 'st_fail': 0x53394E51,
        'op_write': 1, 'op_read': 2, 'op_probe': 3,
        'fread_magic': 0x31445246, 'fread_sentinel': 0x53394600, 'fread_stage_done': 2,
        'flpr_magic': fp.MAGIC, 'flpr_st_ok': fp.ST_OK, 'max_state': 8,
    },
    'blobs': {
        's9pers': b64(pers), 's9pers_sha256': sha(pers),
        'flpr': b64(flpr), 'flpr_len': len(flpr_body), 'flpr_sha256': sha(flpr_body),
        'fread': b64(fread), 'fread_len': len(fread), 'fread_sha256': sha(fread_body),
    },
    'states': states,
    'chains': {'install': inst, 'uninstall': uninst},
    'app': {
        'S9AUTO.BIN': {'size': len(auto), 'sha256': sha(auto)},
        'S9CORE.BIN': {'size': len(coreb), 'sha256': sha(coreb)},
    },
}
with open(os.path.join(ASSETS, 'deploy.json'), 'w', encoding='utf-8', newline='\n') as fh:
    json.dump(doc, fh, separators=(',', ':'), ensure_ascii=False)
open(os.path.join(ASSETS, 'S9AUTO.BIN'), 'wb').write(auto)
open(os.path.join(ASSETS, 'S9CORE.BIN'), 'wb').write(coreb)
print('deploy.json %d B  S9AUTO %d %s  S9CORE %d %s' % (
    os.path.getsize(os.path.join(ASSETS, 'deploy.json')), len(auto), sha(auto)[:16], len(coreb), sha(coreb)[:16]))
