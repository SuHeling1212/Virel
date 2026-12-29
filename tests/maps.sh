#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
check() {
    ./virelc --target arm64-virt-runtime "$1" -o "$TMP/kernel.elf" --heap-bytes 4096
    python3 tests/check_elf.py "$TMP/kernel.elf" "$2"
}
check tests/fixtures/maps/kernel.vir "$(python3 tests/map_expected.py)"
cat > "$TMP/nested.vir" <<'VIR'
a=[{"x":{"a":"1"}}]
b=a
a[0]["x"]["a"]="2"
a[0]["x"]["b"]="3"
io.println(a)
io.println(b)
io.println(a==b)
io.println(b==[{"x":{"a":"1"}}])
io.println(map.values(a[0]))
VIR
check "$TMP/nested.vir" '[{"x": {"a": "2", "b": "3"}}]\n[{"x": {"a": "1"}}]\nfalse\ntrue\n[{"a": "2", "b": "3"}]'
cat > "$TMP/cycle.vir" <<'VIR'
class Base {}
class Holder { m={"key":new Base()} }
class Linked extends Base { h=new Holder() }
func create(n) { x=new Linked(); x.h.m["key"]=x; return n }
x=new Linked()
x.h.m["key"]=x
i=0
while i<60 { create(i); i++ }
io.println(x)
VIR
check "$TMP/cycle.vir" 'Linked { h: Holder { m: {"key": <cycle>} } }'
check tests/fixtures/maps/pressure.vir '{"x": 49, "a": 49, "b": 50, "c": 51, "d": 52}\ncdefghijklmnopqrstuvwxy'
trapcase() {
    printf '%s\n' "$1" > "$TMP/trap.vir"
    check "$TMP/trap.vir" "$2"
}
trapcase 'a={"x":1}; io.println(a["b"])' 'Virel trap: missing map key'
trapcase 'a={}; a["b"]+=1' 'Virel trap: missing map key'
trapcase 'a={"x":[1]}; a["b"][0]=7' 'Virel trap: missing map key'
trapcase 'class X { a={"x":1}; func die() { this.destroy(); return 7 } }; x=new X(); x.a["x"]=x.die()' 'Virel trap: destroyed object reference'
reject() {
    printf '%s\n' "$1" > "$TMP/bad.vir"
    rm -f "$TMP/bad.elf"
    if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf"; then
        echo 'Invalid map accepted' >&2; exit 1
    fi
    test ! -e "$TMP/bad.elf"
}
reject 'm={1:2}'
reject 'm={"a":1,"b":true}'
reject 'm={"a":1}; m[1]=2'
reject 'm={"a":1}; m["x"]=true'
reject 'm=map.put({},true,1)'
reject 'm=map.merge({},{"x":true})'
reject 'm=map.get([1],"k")'
reject 'm=map.get({})'
reject 'm={"a":1}; io.println(m=={"a":true})'
reject 'class X { m={"x":new X()} }; x=new X()'
echo 'Typed Map suite passed.'
