import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile
from tools.packaging import zstd_capsule as gate
from tools.tests import check_artifacts


def archive(entries):
    data = io.BytesIO()
    with zipfile.ZipFile(data, 'w') as jar:
        for name, value in entries.items():
            jar.writestr(name, value)
    return data.getvalue()


class ZstdCapsuleTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.entries = gate.fixture_entries()
        self.pin = patch.object(gate, 'PINS', dict(gate.PINS,
                         capsuleSha256=gate.digest(self.entries[gate.CAPSULE])))
        self.pin.start()
        self.addCleanup(self.pin.stop)

    def check(self, entries, nested=False):
        path = self.root / 'candidate.jar'
        data = archive(entries)
        if nested:
            outer = {
                'fabric.mod.json': b'{"id":"lss","jars":[{"file":"META-INF/jars/common.jar"}]}',
                'META-INF/jars/common.jar': data,
            }
            path.write_bytes(archive(outer))
        else:
            path.write_bytes(data)
        problems = []
        gate.check(path, problems)
        return problems

    def test_valid_flat_and_nested_capsules(self):
        self.assertEqual([], self.check(self.entries))
        self.assertEqual([], self.check(self.entries, nested=True))
        # ZstdRuntime probes external zstd-jni via dotted Class.forName literals;
        # dotted references in ordinary classes must remain allowed.
        with_runtime = dict(self.entries, **{
            'dev/vox/lss/common/store/ZstdRuntime.class': b'com.github.luben.zstd.Zstd',
        })
        self.assertEqual([], self.check(with_runtime))

    def test_coherently_modified_descriptor_and_capsule_still_fail_the_pin(self):
        changed = gate.fixture_entries(self.entries[gate.CAPSULE] + b'changed')
        self.assertTrue(any('independent checked-in digest' in p for p in self.check(changed)))

    def test_descriptor_mismatch_is_rejected(self):
        bad_desc = dict(self.entries, **{
            gate.DESCRIPTOR: self.entries[gate.DESCRIPTOR].replace(
                f'version={gate.PINS["version"]}', 'version=9.9.9')
        })
        self.assertTrue(any('descriptor identity mismatch' in p for p in self.check(bad_desc)))

    def test_bridge_bytecode_version_and_identity_are_checked(self):
        # Downgrade Java 21 (0x41 = 65) to Java 17 (0x3d = 61)
        bridge_17 = self.entries[gate.BRIDGE][:7] + b'\x3d' + self.entries[gate.BRIDGE][8:]
        entries = dict(self.entries, **{
            gate.BRIDGE: bridge_17,
            gate.DESCRIPTOR: self.entries[gate.DESCRIPTOR].replace(
                gate.digest(self.entries[gate.BRIDGE]), gate.digest(bridge_17)),
        })
        self.assertTrue(any('private bridge must be Java 21' in p for p in self.check(entries)))

        wrong_class = gate.fixture_class('dev/vox/lss/zstd/WrongBridge')
        entries = dict(self.entries, **{
            gate.BRIDGE: wrong_class,
            gate.DESCRIPTOR: self.entries[gate.DESCRIPTOR].replace(
                gate.digest(self.entries[gate.BRIDGE]), gate.digest(wrong_class)),
        })
        self.assertTrue(any('private bridge must be Java 21' in p for p in self.check(entries)))

    def test_zero_method_or_incomplete_bridge_is_rejected(self):
        zero_methods = gate.fixture_class('dev/vox/lss/zstd/PrivateZstdBridge', methods=())
        entries = dict(self.entries, **{
            gate.BRIDGE: zero_methods,
            gate.DESCRIPTOR: self.entries[gate.DESCRIPTOR].replace(
                gate.digest(self.entries[gate.BRIDGE]), gate.digest(zero_methods)),
        })
        problems = self.check(entries)
        self.assertTrue(any('missing required public static methods' in p for p in problems), problems)

        for omitted in gate.REQUIRED_BRIDGE_METHODS:
            with self.subTest(omitted=omitted):
                partial = gate.fixture_class(
                    'dev/vox/lss/zstd/PrivateZstdBridge',
                    methods=tuple(m for m in gate.REQUIRED_BRIDGE_METHODS if m != omitted),
                )
                partial_entries = dict(self.entries, **{
                    gate.BRIDGE: partial,
                    gate.DESCRIPTOR: self.entries[gate.DESCRIPTOR].replace(
                        gate.digest(self.entries[gate.BRIDGE]), gate.digest(partial)),
                })
                probs = self.check(partial_entries)
                self.assertTrue(any(omitted in p for p in probs), probs)

    def test_misplaced_capsule_in_undeclared_nested_jar_or_wrong_platform_layer_is_rejected(self):
        # Non-Fabric jar burying capsule inside a nested jar is invisible to URLClassLoader/Shadow
        path = self.root / 'non_fabric_nested.jar'
        path.write_bytes(archive({'META-INF/jars/unreferenced.jar': archive(self.entries)}))
        problems = []
        gate.check(path, problems)
        self.assertTrue(any('directly in the outer jar' in p for p in problems), problems)

        # Fabric jar with capsule in an undeclared nested jar is ignored by Fabric Loader
        path_undeclared = self.root / 'fabric_undeclared_nested.jar'
        path_undeclared.write_bytes(archive({
            'fabric.mod.json': b'{"id":"lss","jars":[{"file":"META-INF/jars/declared.jar"}]}',
            'META-INF/jars/declared.jar': archive({'x.txt': b'x'}),
            'META-INF/jars/rogue.jar': archive(self.entries),
        }))
        problems = []
        gate.check(path_undeclared, problems)
        self.assertTrue(any('declared in fabric.mod.json jars' in p for p in problems), problems)

        # Fabric jar with capsule flat in the outer jar (instead of declared nested common jar)
        path_flat_fabric = self.root / 'fabric_flat_outer.jar'
        path_flat_fabric.write_bytes(archive(dict(self.entries, **{
            'fabric.mod.json': b'{"id":"lss","jars":[{"file":"META-INF/jars/common.jar"}]}',
        })))
        problems = []
        gate.check(path_flat_fabric, problems)
        self.assertTrue(any('declared in fabric.mod.json jars' in p for p in problems), problems)

    def test_flat_native_outside_standard_os_dir_is_rejected(self):
        for stray_native in (
            'foo/libzstd-jni-1.5.7-3.so',
            'META-INF/natives/libzstd-jni-1.5.7-3.dylib',
            'custom/dir/zstd-jni-1.5.7-3.dll',
            'libzstd-jni.so',
            'META-INF/versions/21/foo/libzstd-jni-1.5.7-3.so',
        ):
            with self.subTest(stray_native=stray_native):
                probs = self.check(dict(self.entries, **{stray_native: b'elf'}))
                self.assertTrue(any('exposed flat Zstd native' in p for p in probs), probs)

    def test_missing_native_class_and_module_are_rejected(self):
        for missing in (*gate.NATIVES, 'com/github/luben/zstd/Zstd.class',
                        'com/github/luben/zstd/ZstdException.class',
                        'com/github/luben/zstd/util/Native.class',
                        'module-info.class'):
            with self.subTest(missing=missing):
                with zipfile.ZipFile(io.BytesIO(self.entries[gate.CAPSULE])) as jar:
                    damaged = archive({n: jar.read(n) for n in jar.namelist() if n != missing})
                self.assertTrue(any('missing ' + missing in p for p in self.check(gate.fixture_entries(damaged))))

    def test_unwanted_native_arches_inside_capsule_are_rejected(self):
        for stray in ('linux/ppc64le/libzstd-jni-1.5.7-3.so',
                      'freebsd/amd64/libzstd-jni-1.5.7-3.so',
                      'aix/ppc64/libzstd-jni-1.5.7-3.so'):
            with self.subTest(stray=stray):
                with zipfile.ZipFile(io.BytesIO(self.entries[gate.CAPSULE])) as jar:
                    bloated = {n: jar.read(n) for n in jar.namelist()}
                bloated[stray] = b'elf'
                capsule = archive(bloated)
                with patch.object(gate, 'PINS', dict(gate.PINS, capsuleSha256=gate.digest(capsule))):
                    self.assertTrue(any('natives outside supported matrix' in p
                                        for p in self.check(gate.fixture_entries(capsule))))

    def test_loader_metadata_inside_capsule_is_rejected(self):
        for meta in ('fabric.mod.json', 'META-INF/neoforge.mods.toml', 'META-INF/sponge_plugins.json'):
            with self.subTest(meta=meta):
                with zipfile.ZipFile(io.BytesIO(self.entries[gate.CAPSULE])) as jar:
                    polluted = {n: jar.read(n) for n in jar.namelist()}
                polluted[meta] = b'{}'
                capsule = archive(polluted)
                with patch.object(gate, 'PINS', dict(gate.PINS, capsuleSha256=gate.digest(capsule))):
                    self.assertTrue(any('loader mod metadata' in p
                                        for p in self.check(gate.fixture_entries(capsule))))

    def test_flat_classes_natives_metadata_and_mod_dependencies_are_rejected(self):
        for name, data in {
            'com/github/luben/zstd/Zstd.class': b'x',
            'META-INF/versions/9/com/github/luben/zstd/Zstd.class': b'x',
            'linux/amd64/libzstd-jni-1.5.7-3.so': b'elf',
            'darwin/aarch64/libzstd-jni-1.5.7-3.dylib': b'macho',
            'win/amd64/libzstd-jni-1.5.7-3.dll': b'pe',
            'freebsd/amd64/libzstd-jni-1.5.7-3.so': b'elf',
            'module-info.class': b'com.github.luben.zstd_jni com/github/luben',
            'META-INF/MANIFEST.MF': b'Manifest-Version: 1.0\r\nAutomatic-Module-Name: com.github.luben.zs\r\n td_jni\r\n',
            'dev/vox/AccidentalHostConsumer.class': b'com/github/luben/zstd/Zstd',
            'dev/vox/lss/shaded/com/github/luben/zstd/Zstd.class': b'x',
            'dev/vox/lss/zstd/PrivateZstdBridge.class': b'x',
            'dev/vox/lss/internal/zstd/unexpected.txt': b'x',
            'fabric.mod.json': b'{"jars":[{"file":"META-INF/jars/zstd-jni-slim.jar"}]}',
            'META-INF/jarjar/metadata.json': b'{"group":"com.github.luben"}',
            'META-INF/neoforge.mods.toml': b'modId="zstd_jni"',
            'META-INF/sponge_plugins.json': b'{"plugins":[{"id":"zstd-jni"}]}',
            'META-INF/jarjar/zstd-jni-1.5.7-3.jar': archive({'x': b'x'}),
            'META-INF/jars/zstd-jni-slim.jar': archive({'x': b'x'}),
        }.items():
            with self.subTest(name=name):
                self.assertTrue(self.check(dict(self.entries, **{name: data})))

    def test_duplicate_or_incomplete_runtimes_are_rejected(self):
        self.assertTrue(any('found 0' in p for p in self.check({'dev/vox/lss/Main.class': b'x'})))
        for missing in (gate.CAPSULE, gate.BRIDGE, gate.DESCRIPTOR):
            self.assertTrue(self.check({n: b for n, b in self.entries.items() if n != missing}))
        entries = dict(self.entries, **{'META-INF/jars/duplicate.jar': archive(self.entries)})
        self.assertTrue(any('found 2' in p for p in self.check(entries)))

    def test_duplicate_zip_entry_is_rejected(self):
        data = io.BytesIO()
        with zipfile.ZipFile(data, 'w') as jar:
            for name, value in self.entries.items():
                jar.writestr(name, value)
            with self.assertWarns(UserWarning):
                jar.writestr(gate.CAPSULE, self.entries[gate.CAPSULE])
        path = self.root / 'duplicate.jar'
        path.write_bytes(data.getvalue())
        problems = []
        gate.check(path, problems)
        self.assertTrue(any('duplicate ZIP' in p for p in problems))

    def test_brand_pair_checks_resources_as_well_as_classes(self):
        lss, vss = self.root / 'lss.jar', self.root / 'vss.jar'
        lss.write_bytes(archive(self.entries))
        vss.write_bytes(archive(self.entries))
        problems = []
        gate.check_pair(lss, vss, problems)
        self.assertEqual([], problems)
        for changed in (gate.CAPSULE, gate.BRIDGE, gate.DESCRIPTOR):
            vss.write_bytes(archive(dict(self.entries, **{changed: self.entries[changed] + b'x'
                                      if isinstance(self.entries[changed], bytes) else self.entries[changed] + 'x'})))
            problems = []
            gate.check_pair(lss, vss, problems)
            self.assertTrue(problems, changed)

    def test_fixture_walker_enters_the_opaque_capsule(self):
        name = 'dev/vox/UnwantedFixture.class'
        payload = archive({gate.CAPSULE: archive({name: b'x'})})
        self.assertEqual([gate.CAPSULE + '!/' + name],
                         check_artifacts.violations(payload, {'dev/vox/UnwantedFixture'}))

    def test_fixture_walker_reads_the_opaque_bridge_class_name(self):
        payload = archive({gate.BRIDGE: gate.fixture_class('dev/vox/UnwantedFixture$Nested')})
        self.assertEqual([gate.BRIDGE], check_artifacts.violations(payload, {'dev/vox/UnwantedFixture'}))


if __name__ == '__main__':
    unittest.main()
