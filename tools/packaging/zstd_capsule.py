"""Final-artifact Zstd isolation gate. Capsule identity is pinned independently of its descriptor."""
import hashlib
import io
import json
from pathlib import Path
import re
import struct
import zipfile
from tools.packaging.classfile import class_name

ROOT = Path(__file__).resolve().parents[2]
PREFIX = 'dev/vox/lss/internal/zstd/'
CAPSULE = PREFIX + 'zstd-jni.jar.bin'
BRIDGE = PREFIX + 'bridge.class.bin'
DESCRIPTOR = PREFIX + 'zstd-runtime.properties'
NATIVE_ROOTS = ('linux/', 'win/', 'darwin/', 'freebsd/', 'aix/')
REQUIRED_BRIDGE_METHODS = (
    'initialize(Ljava/io/File;)Ljava/lang/String;',
    'compress([BI)[B',
    'decompress([BI)[B',
    'decompressByteArray([BII[BII)J',
    'getFrameContentSize([B)J',
    'getFrameContentSizeSlice([BII)J',
    'isError(J)Z',
    'extractErrorCode(Ljava/lang/Throwable;)J',
)


def properties(text):
    return dict(line.split('=', 1) for line in text.splitlines()
                if '=' in line and not line.lstrip().startswith('#'))


PINS = properties((ROOT / 'gradle/zstd-runtime.properties').read_text())


def natives_for(version):
    return (
        f'linux/amd64/libzstd-jni-{version}.so',
        f'linux/aarch64/libzstd-jni-{version}.so',
        f'darwin/x86_64/libzstd-jni-{version}.dylib',
        f'darwin/aarch64/libzstd-jni-{version}.dylib',
        f'win/amd64/libzstd-jni-{version}.dll',
        f'win/aarch64/libzstd-jni-{version}.dll',
    )


NATIVES = natives_for(PINS['version'])


def digest(data):
    return hashlib.sha256(data).hexdigest()


def archives(data, label='', depth=0):
    if depth > 8:
        raise ValueError('nested archive depth exceeds bound')
    with zipfile.ZipFile(io.BytesIO(data)) as jar:
        yield label, jar
        for entry in jar.infolist():
            if entry.filename.endswith('.jar'):
                if entry.file_size > 256 * 1024 * 1024:
                    raise ValueError('nested jar exceeds bound')
                yield from archives(jar.read(entry), label + entry.filename + '!/', depth + 1)


def bridge_public_static_methods(data):
    """Return {name + descriptor} for all concrete public static methods in a JVM classfile."""
    if len(data) < 10 or data[:4] != b'\xca\xfe\xba\xbe':
        raise ValueError('invalid classfile magic')
    count = struct.unpack_from('>H', data, 8)[0]
    pool = [None] * count
    offset, index = 10, 1
    sizes = {3: 4, 4: 4, 5: 8, 6: 8, 7: 2, 8: 2, 9: 4, 10: 4, 11: 4,
             12: 4, 15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2}
    while index < count:
        tag = data[offset]
        offset += 1
        if tag == 1:
            size = struct.unpack_from('>H', data, offset)[0]
            offset += 2
            if offset + size > len(data):
                raise ValueError('truncated classfile UTF8 entry')
            pool[index] = data[offset:offset + size].decode('utf-8')
            offset += size
        elif tag in sizes:
            offset += sizes[tag]
            if tag in (5, 6):
                index += 1
        else:
            raise ValueError(f'unsupported classfile constant pool tag {tag}')
        if offset > len(data):
            raise ValueError('truncated classfile constant pool')
        index += 1
    interfaces_count = struct.unpack_from('>H', data, offset + 6)[0]
    offset += 8 + 2 * interfaces_count
    fields_count = struct.unpack_from('>H', data, offset)[0]
    offset += 2
    for _ in range(fields_count):
        attrs = struct.unpack_from('>H', data, offset + 6)[0]
        offset += 8
        for _ in range(attrs):
            attr_len = struct.unpack_from('>I', data, offset + 2)[0]
            offset += 6 + attr_len
    methods_count = struct.unpack_from('>H', data, offset)[0]
    offset += 2
    found = set()
    for _ in range(methods_count):
        flags, name_idx, desc_idx, attrs = struct.unpack_from('>4H', data, offset)
        offset += 8
        if (flags & 0x0009) == 0x0009 and not (flags & 0x0400):
            name = pool[name_idx]
            desc = pool[desc_idx]
            if not isinstance(name, str) or not isinstance(desc, str):
                raise ValueError('invalid method name/descriptor constant pool index')
            found.add(name + desc)
        for _ in range(attrs):
            attr_len = struct.unpack_from('>I', data, offset + 2)[0]
            offset += 6 + attr_len
    if offset > len(data):
        raise ValueError('truncated classfile member table')
    return found


def check(jar_path, problems):
    """Exactly one capsule/bridge/descriptor, platform-visible placement, no public Zstd classes or flat natives."""
    base = Path(jar_path).name
    found = []
    is_fabric = False
    declared_fabric_jars = set()
    try:
        for label, jar in archives(Path(jar_path).read_bytes()):
            names = jar.namelist()
            if label == '' and 'fabric.mod.json' in names:
                is_fabric = True
                mod_meta = json.loads(jar.read('fabric.mod.json').decode('utf-8'))
                declared_fabric_jars = {
                    entry['file'] + '!/'
                    for entry in (mod_meta.get('jars') or [])
                    if isinstance(entry, dict) and isinstance(entry.get('file'), str)
                    and entry['file'].endswith('.jar')
                }
            if len(names) != len(set(names)):
                problems.append(f'{base}!{label}: duplicate ZIP entries')
            for name in names:
                normalized = re.sub(r'^META-INF/versions/[0-9]+/', '', name)
                low = normalized.lower()
                if (normalized.startswith('com/github/luben/')
                        or normalized == 'dev/vox/lss/zstd/PrivateZstdBridge.class'
                        or (normalized.endswith('.class') and '/zstd/' in normalized
                            and normalized.startswith('dev/vox/lss/'))):
                    problems.append(f'{base}!{label}: exposed or relocated Zstd class/resource {name}')
                if ((normalized.startswith(NATIVE_ROOTS) and not normalized.endswith('/'))
                        or (low.endswith(('.so', '.dylib', '.dll', '.jnilib')) and 'zstd' in low)):
                    problems.append(f'{base}!{label}: exposed flat Zstd native/resource {name}')
                if normalized.endswith('.class') and b'com/github/luben/' in jar.read(name):
                    problems.append(f'{base}!{label}: ordinary class/module exposes or links Zstd: {name}')
                if normalized == 'module-info.class' and b'com.github.luben.zstd_jni' in jar.read(name):
                    problems.append(f'{base}!{label}: ordinary Zstd module descriptor')
                if name == 'META-INF/MANIFEST.MF':
                    manifest = re.sub(r'\r?\n ', '', jar.read(name).decode('utf-8'))
                    if re.search(r'^Automatic-Module-Name:\s*[^\r\n]*zstd', manifest, re.I | re.M):
                        problems.append(f'{base}!{label}: ordinary Zstd automatic module')
                if name.endswith('.jar') and 'zstd' in name.lower():
                    problems.append(f'{base}!{label}: Zstd must not be a discoverable nested jar: {name}')
                if name.startswith(PREFIX) and name not in (CAPSULE, BRIDGE, DESCRIPTOR) and not name.endswith('/'):
                    problems.append(f'{base}!{label}: unexpected private Zstd resource {name}')
                if name in ('fabric.mod.json', 'META-INF/jarjar/metadata.json', 'META-INF/neoforge.mods.toml',
                            'META-INF/sponge_plugins.json', 'velocity-plugin.json'):
                    metadata = jar.read(name).decode('utf-8')
                    if re.search(r'zstd[-_]jni|com\.github\.luben|internal/zstd|lss-zstd', metadata, re.I):
                        problems.append(f'{base}!{label}: loader metadata exposes/requires Zstd')
            private = [name for name in (CAPSULE, BRIDGE, DESCRIPTOR) if name in names]
            if private:
                if len(private) != 3:
                    problems.append(f'{base}!{label}: incomplete private Zstd capsule/bridge/descriptor')
                else:
                    found.append(label)
                    _check_payload(base + '!' + label, jar, problems)
        if len(found) != 1:
            problems.append(f'{base}: expected exactly one private Zstd runtime, found {len(found)}')
        elif is_fabric:
            if found[0] not in declared_fabric_jars:
                problems.append(
                    f'{base}: Fabric private Zstd runtime must reside in a nested jar declared in '
                    f'fabric.mod.json jars, found at {found[0] or "<outer>"}'
                )
        elif found[0] != '':
            problems.append(
                f'{base}: non-Fabric private Zstd runtime must reside directly in the outer jar, '
                f'found in nested {found[0]}'
            )
    except (OSError, ValueError, KeyError, IndexError, TypeError, struct.error, UnicodeError, zipfile.BadZipFile) as failure:
        problems.append(f'{base}: unreadable private Zstd resources: {failure}')


def _check_payload(label, jar, problems):
    capsule, bridge = jar.read(CAPSULE), jar.read(BRIDGE)
    descriptor = properties(jar.read(DESCRIPTOR).decode('utf-8'))
    if digest(capsule) != PINS['capsuleSha256']:
        problems.append(f'{label}: Zstd capsule differs from independent checked-in digest')
    expected = {
        'version': PINS['version'],
        'stockSha256': PINS['stockSha256'],
        'sha256': digest(capsule),
        'size': str(len(capsule)),
        'bridgeSha256': digest(bridge),
    }
    if descriptor != expected:
        problems.append(f'{label}: private Zstd descriptor identity mismatch')
    if (len(bridge) < 8 or bridge[:4] != b'\xca\xfe\xba\xbe'
            or struct.unpack('>H', bridge[6:8])[0] != 65
            or b'com/github/luben/zstd/Zstd' not in bridge
            or class_name(bridge) != 'dev/vox/lss/zstd/PrivateZstdBridge'):
        problems.append(f'{label}: private bridge must be Java 21 with unrelocated Zstd references')
    else:
        methods = bridge_public_static_methods(bridge)
        missing_methods = [m for m in REQUIRED_BRIDGE_METHODS if m not in methods]
        if missing_methods:
            problems.append(
                f'{label}: private bridge missing required public static methods: {", ".join(missing_methods)}'
            )
    with zipfile.ZipFile(io.BytesIO(capsule)) as inner:
        names = inner.namelist()
        if len(names) != len(set(names)):
            problems.append(f'{label}: duplicate capsule ZIP entries')
        expected_natives = natives_for(PINS['version'])
        required = (*expected_natives, 'module-info.class',
                    'com/github/luben/zstd/Zstd.class',
                    'com/github/luben/zstd/ZstdException.class',
                    'com/github/luben/zstd/util/Native.class')
        for name in required:
            if name not in names or not inner.read(name):
                problems.append(f'{label}: Zstd capsule missing {name}')
        unexpected = [name for name in names
                      if name.startswith(NATIVE_ROOTS) and name not in expected_natives
                      and not name.endswith('/')]
        if unexpected:
            problems.append(f'{label}: Zstd capsule has natives outside supported matrix: {unexpected[0]}')
        if any(name in names for name in ('fabric.mod.json', 'META-INF/neoforge.mods.toml',
                                           'META-INF/sponge_plugins.json', 'velocity-plugin.json')):
            problems.append(f'{label}: capsule must not carry loader mod metadata')


def resource_digests(jar_path):
    result = []
    for label, jar in archives(Path(jar_path).read_bytes()):
        for name in (CAPSULE, BRIDGE, DESCRIPTOR):
            if name in jar.namelist():
                result.append((name, digest(jar.read(name))))
    return sorted(result)


def check_pair(lss, vss, problems):
    if resource_digests(lss) != resource_digests(vss):
        problems.append(f'{Path(vss).name}: private Zstd resources differ from LSS pair')


def fixture_entries(capsule=None):
    """Synthetic payload for checker tests only. Callers explicitly pin its digest."""
    if capsule is None:
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, 'w') as jar:
            for name in (*natives_for(PINS['version']), 'module-info.class',
                         'com/github/luben/zstd/Zstd.class',
                         'com/github/luben/zstd/ZstdException.class',
                         'com/github/luben/zstd/util/Native.class'):
                # Fixed timestamp keeps fixtures deterministic across repeated calls.
                jar.writestr(zipfile.ZipInfo(name), b'x')
        capsule = buf.getvalue()
    bridge = fixture_class('dev/vox/lss/zstd/PrivateZstdBridge')
    desc = (f'version={PINS["version"]}\nstockSha256={PINS["stockSha256"]}\n'
            f'size={len(capsule)}\nsha256={digest(capsule)}\nbridgeSha256={digest(bridge)}\n')
    return {CAPSULE: capsule, BRIDGE: bridge, DESCRIPTOR: desc}


def fixture_class(name, methods=REQUIRED_BRIDGE_METHODS):
    def utf8(value):
        encoded = value.encode('utf-8')
        return b'\x01' + struct.pack('>H', len(encoded)) + encoded

    cp = [
        utf8(name),                          # 1
        b'\x07\x00\x01',                     # 2: this_class
        utf8('java/lang/Object'),            # 3
        b'\x07\x00\x03',                     # 4: super_class
        utf8('com/github/luben/zstd/Zstd'),  # 5
    ]
    method_entries = []
    next_idx = 6
    for sig in methods:
        paren = sig.index('(')
        m_name, m_desc = sig[:paren], sig[paren:]
        cp.append(utf8(m_name))
        name_idx = next_idx
        next_idx += 1
        cp.append(utf8(m_desc))
        desc_idx = next_idx
        next_idx += 1
        method_entries.append(struct.pack('>4H', 0x0009, name_idx, desc_idx, 0))

    return (b'\xca\xfe\xba\xbe\x00\x00\x00\x41'
            + struct.pack('>H', next_idx)
            + b''.join(cp)
            + struct.pack('>5H', 0x0031, 2, 4, 0, 0)
            + struct.pack('>H', len(method_entries))
            + b''.join(method_entries)
            + struct.pack('>H', 0))
