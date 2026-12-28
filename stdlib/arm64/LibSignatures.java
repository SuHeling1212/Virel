import java.util.Map;
import java.util.Set;

/** Target intrinsics shared by module resolution, effect analysis and lowering. */
final class LibSignatures {
    private LibSignatures() {}
    static final Map<String,Integer> STRING_BUILTINS=Map.of("string",1,"string.length",1,"string.codePointAt",2,"string.fromCodePoint",1,"string.slice",3,"string.indexOf",2,"string.contains",2);
    static final Map<String,Integer> MAP_BUILTINS=Map.of("map.get",2,"map.put",3,"map.remove",2,"map.contains",2,"map.keys",1,"map.values",1,"map.merge",2,"map.empty",1);
    static final Map<String,Integer> IO_BUILTINS=Map.of("io.readKey",0,"io.readLine",0,"io.read",1,"io.write",1);
    static final Map<String,Integer> TEXT_BUILTINS=Map.of("string.split",2,"string.join",2,"string.replace",3,"string.trim",1,"string.upper",1,"string.lower",1,"string.encode",1,"string.decode",1);
    static final Map<String,Integer> ARRAY_BUILTINS=Map.ofEntries(Map.entry("array.append",2),Map.entry("array.insert",3),Map.entry("array.remove",2),Map.entry("array.slice",3),Map.entry("array.concat",2),Map.entry("array.reverse",1),Map.entry("array.contains",2),Map.entry("array.indexOf",2),Map.entry("array.sort",1),Map.entry("array.map",2),Map.entry("array.filter",2));
    static final Map<String,Integer> CORE_BUILTINS=Map.ofEntries(
        Map.entry("number",1),Map.entry("boolean",1),Map.entry("type",1),Map.entry("is",2),Map.entry("assert",1),
        Map.entry("intrinsic.numerator",1),Map.entry("intrinsic.denominator",1),Map.entry("intrinsic.quotient",1),Map.entry("intrinsic.isqrt",1));
    static final Set<String> CAP_BUILTINS=Set.of("Memory.allocate","Memory.sizeOf","Memory.pageSize","device.get","hardware.register","Timer.wait","Timer.waitDevice","Timer.arm","Timer.interrupts","CPU.level","CPU.id","CPU.start","IRQ.wait","IRQ.signal","Pages.allocate","Pages.free","Pages.map","Pages.unmap","CPU.create","CPU.resume","CPU.release","CPU.resumeA","CPU.resumeB","CPU.yield","CPU.value","CPU.mapA","CPU.mapB","CPU.unmapA","CPU.unmapB","Shared.load","Shared.store","Shared.fetchAdd","Shared.fence");
}
