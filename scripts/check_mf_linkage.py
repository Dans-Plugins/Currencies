#!/usr/bin/env python3
"""Link Currencies' references to Medieval Factions against real Medieval Factions jars.

Currencies is compiled against an old Medieval Factions API jar (lib/medieval-factions-5.5.0.jar),
and borrows Kotlin, jOOQ, Flyway, HikariCP, H2 and the rest from the copies Medieval Factions
shades under ``com.dansplugins.factionsystem.shadow``. A class, method, field or constructor that
compiled against 5.5.0 but is missing (or changed its JVM signature) in a newer Medieval Factions
compiles fine and passes every unit test, then fails on a live server with ``NoSuchMethodError``,
``NoSuchFieldError``, ``NoClassDefFoundError`` or ``AbstractMethodError``. This script does the
JVM's linking ahead of time:

* every class, field and method reference in the Currencies jar whose owner lives under
  ``com/dansplugins/factionsystem/`` (Medieval Factions' API and its shaded libraries) is resolved
  in each Medieval Factions jar given, the way the JVM resolves it (superclasses, then
  superinterfaces), with the referenced descriptor matched exactly;
* each resolved member must keep the static-ness it had in the baseline jar;
* every class in the Currencies jar that extends or implements a Medieval Factions type must
  implement each abstract method that type declares in the jar checked.

Each Medieval Factions jar is checked on its own, with the Spigot API jar(s) given by
``--classpath`` for the Bukkit types Medieval Factions extends. Member lookups that leave the
classpath for the JDK (``java/...``) are accepted. A reference listed with ``--allow`` (as
``owner.name:descriptor`` or ``owner``) is reported but does not fail the check: that is for code
paths Currencies only takes on versions where the member exists (``MfCopies`` reaches the data
class ``copy`` methods by reflection, for instance, so it holds no linked reference to them).

Exit status: 0 when every jar links, 1 when any reference is unresolved, 2 on bad input.

Usage:
    check_mf_linkage.py --plugin build/libs/currencies-all.jar \\
        --classpath spigot-api.jar  mf-5.8.1-all.jar mf-11.2.0-all.jar
"""

import argparse
import os
import shutil
import struct
import sys
import zipfile

MF_PREFIX = "com/dansplugins/factionsystem/"

ACC_STATIC = 0x0008
ACC_PRIVATE = 0x0002
ACC_INTERFACE = 0x0200
ACC_ABSTRACT = 0x0400


class ClassFile:
    __slots__ = ("name", "super", "interfaces", "access", "fields", "methods", "refs", "class_refs")

    def __init__(self, data, want_refs):
        if data[:4] != b"\xca\xfe\xba\xbe":
            raise ValueError("not a class file")
        pos = 8
        (count,) = struct.unpack_from(">H", data, pos)
        pos += 2
        pool = [None] * count
        i = 1
        while i < count:
            tag = data[pos]
            pos += 1
            if tag == 1:
                (length,) = struct.unpack_from(">H", data, pos)
                pos += 2
                pool[i] = ("utf8", data[pos:pos + length].decode("utf-8", "replace"))
                pos += length
            elif tag in (3, 4):
                pos += 4
            elif tag in (5, 6):
                pos += 8
                i += 1
            elif tag in (7, 8, 16, 19, 20):
                pool[i] = (tag, struct.unpack_from(">H", data, pos)[0])
                pos += 2
            elif tag in (9, 10, 11, 12, 17, 18):
                pool[i] = (tag,) + struct.unpack_from(">HH", data, pos)
                pos += 4
            elif tag == 15:
                pos += 3
            else:
                raise ValueError("unknown constant pool tag %d" % tag)
            i += 1

        def utf8(index):
            return pool[index][1]

        def class_name(index):
            return utf8(pool[index][1])

        self.access, this_class, super_class, n_interfaces = struct.unpack_from(">HHHH", data, pos)
        pos += 8
        self.name = class_name(this_class)
        self.super = class_name(super_class) if super_class else None
        self.interfaces = [class_name(struct.unpack_from(">H", data, pos + 2 * k)[0]) for k in range(n_interfaces)]
        pos += 2 * n_interfaces

        def members(pos):
            (n,) = struct.unpack_from(">H", data, pos)
            pos += 2
            out = {}
            for _ in range(n):
                access, name, desc, n_attrs = struct.unpack_from(">HHHH", data, pos)
                pos += 8
                for _ in range(n_attrs):
                    (length,) = struct.unpack_from(">I", data, pos + 2)
                    pos += 6 + length
                out[(utf8(name), utf8(desc))] = access
            return out, pos

        self.fields, pos = members(pos)
        self.methods, pos = members(pos)

        self.refs = []
        self.class_refs = set()
        if want_refs:
            for entry in pool:
                if entry is None:
                    continue
                if entry[0] == 7:
                    self.class_refs.add(utf8(entry[1]))
                elif entry[0] in (9, 10, 11):
                    kind = "field" if entry[0] == 9 else "method"
                    owner = class_name(entry[1])
                    nat = pool[entry[2]]
                    self.refs.append((kind, owner, utf8(nat[1]), utf8(nat[2])))


JDK_PACKAGES = ("java/", "javax/", "jdk/", "sun/")


def find_java_base(explicit=None):
    """The JDK's java.base.jmod, for members Medieval Factions types inherit from the JDK."""
    homes = [explicit, os.environ.get("JAVA_HOME")]
    java = shutil.which("java")
    if java:
        homes.append(os.path.dirname(os.path.dirname(os.path.realpath(java))))
    for home in homes:
        if home:
            path = os.path.join(home, "jmods", "java.base.jmod")
            if os.path.isfile(path):
                return path
    return None


class ClassPath:
    """Jars (and optionally java.base.jmod) indexed by class name; classes are parsed on first use."""

    def __init__(self, jars, java_base=None):
        self.index = {}
        self.parsed = {}
        self.overlay = {}
        self.zips = []
        self.has_jdk = java_base is not None
        for jar, prefix in [(j, "") for j in jars] + ([(java_base, "classes/")] if java_base else []):
            zf = zipfile.ZipFile(jar)
            self.zips.append(zf)
            for entry in zf.namelist():
                if not entry.endswith(".class") or not entry.startswith(prefix):
                    continue
                name = entry[len(prefix):-6]
                if name.startswith("META-INF/") or name in self.index:
                    continue
                if prefix == "" and name.startswith(JDK_PACKAGES):
                    continue
                self.index[name] = (zf, entry)

    def close(self):
        for zf in self.zips:
            zf.close()

    def get(self, name):
        if name in self.overlay:
            return self.overlay[name]
        if name not in self.parsed:
            located = self.index.get(name)
            cls = None
            if located is not None:
                try:
                    cls = ClassFile(located[0].read(located[1]), want_refs=False)
                except ValueError:
                    cls = None
            self.parsed[name] = cls
        return self.parsed[name]

    def _supertypes(self, name, seen):
        """Superclasses first, then every superinterface; yields names, found or not."""
        cls = self.get(name)
        if cls is None or name in seen:
            return
        seen.add(name)
        if cls.super:
            yield cls.super
            yield from self._supertypes(cls.super, seen)
        for itf in cls.interfaces:
            yield itf
            yield from self._supertypes(itf, seen)

    def resolve(self, kind, owner, name, desc):
        """Returns (access, holder) when found, ("jdk", None) when lookup left for the JDK, or None."""
        if owner.startswith("["):
            return ("jdk", None)
        start = self.get(owner)
        if start is None:
            return None
        left_classpath = False
        for candidate in [owner] + list(self._supertypes(owner, set())):
            cls = self.get(candidate)
            if cls is None:
                # Without a JDK to look in, a lookup that reaches a JDK supertype is not verified.
                if not self.has_jdk and candidate.startswith(JDK_PACKAGES):
                    left_classpath = True
                continue
            table = cls.fields if kind == "field" else cls.methods
            access = table.get((name, desc))
            if access is not None:
                return (access, candidate)
        if left_classpath:
            return ("jdk", None)
        return None

    def abstract_methods(self, name):
        """Abstract methods a concrete subclass of `name` must implement, and the ones it inherits."""
        abstract, concrete = {}, set()
        chain = [name] + list(self._supertypes(name, set()))
        for candidate in chain:
            cls = self.get(candidate)
            if cls is None:
                continue
            for key, access in cls.methods.items():
                if key[0] in ("<init>", "<clinit>") or access & (ACC_STATIC | ACC_PRIVATE):
                    continue
                if access & ACC_ABSTRACT:
                    abstract.setdefault(key, candidate)
                else:
                    concrete.add(key)
        return abstract, concrete


def descriptor_types(desc):
    out, i = [], 0
    while i < len(desc):
        if desc[i] == "L":
            end = desc.index(";", i)
            out.append(desc[i + 1:end])
            i = end + 1
        else:
            i += 1
    return out


def load_plugin(jar):
    classes = {}
    with zipfile.ZipFile(jar) as zf:
        for entry in zf.namelist():
            if entry.endswith(".class") and not entry.startswith("META-INF/"):
                cls = ClassFile(zf.read(entry), want_refs=True)
                classes[cls.name] = cls
    return classes


def is_mf(name):
    return name.startswith(MF_PREFIX)


def collect(plugin):
    """Every Medieval Factions reference in the plugin, with the plugin classes that make it."""
    members, classes = {}, {}
    for cls in plugin.values():
        for kind, owner, name, desc in cls.refs:
            # A reference to a class of the plugin's own resolves inside the plugin, except that
            # a method it inherits from Medieval Factions is still looked up in Medieval Factions.
            if is_mf(owner) and owner not in plugin:
                members.setdefault((kind, owner, name, desc), set()).add(cls.name)
            for t in descriptor_types(desc):
                if is_mf(t) and t not in plugin:
                    classes.setdefault(t, set()).add(cls.name)
        for ref in cls.class_refs:
            base = ref.lstrip("[")
            if base.startswith("L"):
                base = base[1:-1]
            if is_mf(base) and base not in plugin:
                classes.setdefault(base, set()).add(cls.name)
        for sup in [cls.super] + cls.interfaces:
            if sup and is_mf(sup) and sup not in plugin:
                classes.setdefault(sup, set()).add(cls.name)
    return members, classes


def fmt(ref):
    kind, owner, name, desc = ref
    return "%s %s.%s:%s" % (kind, owner, name, desc)


def check(plugin, members, classes, classpath, baseline, allow):
    problems, allowed = [], []

    def report(keys, message, users):
        line = "%s (used by %s)" % (message, ", ".join(sorted(users)[:3]) + (" ..." if len(users) > 3 else ""))
        (allowed if any(k in allow for k in keys) else problems).append(line)

    for name, users in sorted(classes.items()):
        if classpath.get(name) is None:
            report([name], "missing class %s" % name, users)

    for ref, users in sorted(members.items()):
        kind, owner, name, desc = ref
        key = "%s.%s:%s" % (owner, name, desc)
        if classpath.get(owner) is None:
            continue  # already reported as a missing class
        found = classpath.resolve(kind, owner, name, desc)
        if found is None:
            report([key, owner], "missing %s" % fmt(ref), users)
            continue
        if found[0] == "jdk":
            continue
        access = found[0]
        if access & ACC_PRIVATE and found[1] != owner:
            report([key], "private %s" % fmt(ref), users)
        if baseline is not None:
            base = baseline.resolve(kind, owner, name, desc)
            if base and base[0] != "jdk" and (base[0] & ACC_STATIC) != (access & ACC_STATIC):
                report([key], "%s changed between static and instance" % fmt(ref), users)

    # The plugin's own classes take part in the hierarchy walk, so a method a plugin class or
    # its Medieval Factions superclass implements counts for every interface it implements.
    classpath.overlay = plugin
    try:
        for cls in plugin.values():
            if cls.access & (ACC_ABSTRACT | ACC_INTERFACE):
                continue
            chain = [cls.name] + list(classpath._supertypes(cls.name, set()))
            if not any(is_mf(s) and s not in plugin for s in chain):
                continue
            if any(classpath.get(s) is None and is_mf(s) for s in chain):
                continue  # already reported as a missing class
            abstract, concrete = classpath.abstract_methods(cls.name)
            for key, holder in sorted(abstract.items()):
                if key not in concrete:
                    report(["%s.%s:%s" % (holder, key[0], key[1]), holder],
                           "unimplemented abstract method %s.%s:%s" % (holder, key[0], key[1]), {cls.name})
    finally:
        classpath.overlay = {}
    return problems, allowed


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--plugin", required=True, help="the Currencies jar (the shadow jar, after relocation)")
    parser.add_argument("--classpath", action="append", default=[], help="extra jar for every check, such as spigot-api")
    parser.add_argument("--baseline", help="Medieval Factions jar the plugin was compiled against, for the static check")
    parser.add_argument("--allow", action="append", default=[], help="reference (owner.name:desc, or owner) not to fail on")
    parser.add_argument("--jdk", help="JDK home whose jmods/java.base.jmod is used (default: JAVA_HOME, then java on PATH)")
    parser.add_argument("mf_jars", nargs="+", help="Medieval Factions jars to link against")
    args = parser.parse_args(argv)

    try:
        plugin = load_plugin(args.plugin)
    except (OSError, zipfile.BadZipFile, ValueError) as e:
        print("cannot read plugin jar %s: %s" % (args.plugin, e), file=sys.stderr)
        return 2
    members, classes = collect(plugin)
    print("%s: %d Medieval Factions member references, %d classes" % (args.plugin, len(members), len(classes)))

    java_base = find_java_base(args.jdk)
    if java_base is None:
        print("warning: no jmods/java.base.jmod found; members inherited from JDK types are not verified")
    baseline = ClassPath([args.baseline] + args.classpath, java_base) if args.baseline else None
    allow = set(args.allow)
    failed = False
    for jar in args.mf_jars:
        try:
            classpath = ClassPath([jar] + args.classpath, java_base)
        except (OSError, zipfile.BadZipFile) as e:
            print("cannot read %s: %s" % (jar, e), file=sys.stderr)
            return 2
        problems, allowed = check(plugin, members, classes, classpath, baseline, allow)
        status = "FAIL" if problems else "ok"
        print("%-4s %s (%d unresolved, %d allowed)" % (status, jar, len(problems), len(allowed)))
        for line in problems:
            print("     " + line)
        for line in allowed:
            print("     allowed: " + line)
        failed = failed or bool(problems)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
