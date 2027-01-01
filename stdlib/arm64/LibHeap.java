import java.util.*;

final class LibHeap {
    private static void frameScanner(RuntimeArm64 rt){
        rt.label("gc_frame");
        rt.ld(21,19,0);
        for(int id=0;id<rt.frames.size();id++){
            rt.imm(3,id);
            rt.cmp(21,3);
            rt.bc(RuntimeArm64.EQ,"gc_frame_"+id);
        }
        rt.branch("trap");
        for(int id=0;id<rt.frames.size();id++){
            var frame=rt.frames.get(id);
            if(!frame.clear().isEmpty()){
                rt.label("frame_init_"+id);
                rt.imm(16,id);
                rt.st(16,29,0);
                frame.clear().stream().forEach(i->rt.st(31,29,i*8));
                rt.branch("frame_body_"+id);
            }
            rt.label("gc_frame_"+id);
            frame.roots().stream().forEach(i->{
                rt.ld(0,19,i*8);
                rt.call("mark_pointer");
            });
            if(frame.entry()){
                // Three globally cached device objects are outside the entry frame.
                rt.imm(19,rt.STACK_TOP-32);
                for(int i=0;i<3;i++){rt.ld(0,19,8*i);rt.call("mark_pointer");}
                rt.branch("gc_work");
            }
            else{
                rt.ld(22,19,frame.size());
                rt.addFrameOffset(19,19,frame.size()+16);
                rt.branch("gc_roots_loop");
            }
        }
    }
    // Dispatch on the dynamic class, including inherited fields. A number is
    // a possible edge (large integers and fractions live in the heap).
    // Booleans, padding and the two instance header words are never edges.
    private static void traceInstances(RuntimeArm64 rt) {
        rt.label("gc_instance");
        rt.ld(21,19,8);
        for(var k:rt.classes.values()){
            rt.imm(3,k.id);
            rt.cmp(21,3);
            rt.bc(RuntimeArm64.EQ,"gc_fields_"+k.id);
        }
        rt.branch("trap");
        for(var k:rt.classes.values()){
            rt.label("gc_fields_"+k.id);
            for(var f:k.fields.values()){
                if(f.type()==RuntimeArm64.Ty.BOOL)continue;
                rt.ld(0,19,f.offset());
                rt.call("mark_pointer");
            }
            rt.branch("gc_work");
        }
    }
    static void bitmapAddress(RuntimeArm64 rt) {
        // x9..x13 are invariant during collection. LSLV masks to six bits.
        rt.sub(2, 0, 9);
        rt.udiv(2, 2, 10);
        rt.udiv(3, 2, 11);
        rt.madd(3, 3, 10, 12);
        rt.lslv(4, 13, 2);
    }
    // Zero denotes a free block. The first three states encode how many
    // metadata words precede tagged values. Leaf blocks never enter the queue.
    private static final int CAPTURES=1, SEQUENCE=2, INSTANCE=3, LEAF=4, MARK=4;
    private record Layout(String name, boolean zero, int state) {
        String slow(){return "slow_layout_"+state;}
    }
    private static final List<Layout> layouts=List.of(
        new Layout("overwrite",false,SEQUENCE),new Layout("leaf_full",false,LEAF),
        new Layout("closure",true,CAPTURES),new Layout("instance",true,INSTANCE),
        new Layout("leaf",true,LEAF),new Layout("array",true,SEQUENCE));
    // x4 is the rejected bump end. Only use the allocator scratch registers.
    // Overwrite callers fill the entire payload before the next safepoint.
    // A short tail goes to the slow allocator so no slack is left uninitialized.
    private static void reuseHead(RuntimeArm64 rt, Layout layout) {
        String entry="reuse_"+layout.name;
        rt.label(entry);
        // EL1 free blocks may contain discarded physical pages. All reuse
        // goes through the transactional recommit path below.
        if(rt.kernelHeap){rt.branch(layout.slow());return;}
        rt.sub(4, 4, 28);
        rt.imm(3, rt.bitmapEnd);
        rt.ld(3, 3, 0);
        rt.zeroCmp(3);
        rt.bc(RuntimeArm64.EQ, layout.slow());
        rt.ld(5, 3, 0);
        rt.cmp(5, 4);
        rt.bc(RuntimeArm64.LO, layout.slow());
        rt.sub(5, 5, 4);
        rt.zeroCmp(5);
        rt.bc(RuntimeArm64.EQ, entry+"_exact");
        // Any nonzero tail must hold a header plus the next free link.
        rt.subi(5, 5, 24);
        rt.zeroCmp(5);
        rt.bc(RuntimeArm64.LT, layout.slow());
        rt.addi(5, 5, 24);
        rt.st(4, 3, 0);
        rt.add(4, 3, 4);
        rt.st(5, 4, 0);
        rt.st(31, 4, 8);
        rt.ld(5, 3, 16);
        rt.st(5, 4, 16);
        rt.branch(entry+"_publish");
        rt.label(entry+"_exact");
        rt.ld(4, 3, 16);
        rt.label(entry+"_publish");
        rt.imm(5, rt.bitmapEnd);
        rt.st(4, 5, 0);
        rt.imm(5, layout.state());
        rt.st(5, 3, 8);
        rt.st(0, 3, 16);
        rt.addi(0, 3, 16);
        if (!layout.zero) {
            rt.ret();
            return;
        }
        rt.ld(4, 3, 0);
        rt.add(4, 3, 4);
        rt.addi(3, 0, 8);
        rt.branch("alloc_fast_zero");
    }
    private static void bump(RuntimeArm64 rt, Layout layout) {
        rt.label("alloc_"+layout.name);
        rt.imm(3, (rt.heapEnd - rt.HEAP_START) / 8 - 3);
        rt.cmp(0, 3);
        rt.bc(RuntimeArm64.HI, rt.kernelHeap?"kernel_heap_oom":"memory_trap");
        rt.imm(3, 8);
        rt.madd(4, 0, 3, 28);
        rt.addi(4, 4, 24);
        if(rt.elasticHeap){rt.imm(5,rt.bitmapEnd);rt.ld(5,5,8);}
        else rt.imm(5, rt.heapEnd);
        rt.cmp(4, 5);
        rt.bc(RuntimeArm64.HI, "reuse_"+layout.name);
        rt.sub(3, 4, 28);
        rt.st(3, 28, 0);
        rt.imm(3, layout.state());
        rt.st(3, 28, 8);
        rt.st(0, 28, 16);
        rt.addi(0, 28, 16);
        rt.mov(28, 4);
        if(!layout.zero){rt.ret();return;}
        rt.addi(3, 0, 8);
        // The ordinary array entry falls through into the zero loop.
        if(layout!=layouts.getLast())rt.branch("alloc_fast_zero");
    }
    static void heapRuntime(RuntimeArm64 rt) {
        // Bump and reuse know the layout statically. The saved scratch x5
        // carries the requested state through a slow-path collection.
        for(Layout layout:layouts)bump(rt,layout);
        rt.label("alloc_fast_zero");
        rt.cmp(3, 4);
        rt.bc(RuntimeArm64.HS, "alloc_fast_done");
        rt.st(31, 3, 0);
        rt.addi(3, 3, 8);
        rt.branch("alloc_fast_zero");
        rt.label("alloc_fast_done");
        rt.ret();

        for(Layout layout:layouts)reuseHead(rt,layout);

        // Slow path snapshots every caller register that can hold a live reference.
        // x3/x4 are scratch at this interface and may be overwritten by the stack guard.
        for(int state=CAPTURES;state<=LEAF;state++){
            rt.label("slow_layout_"+state);
            rt.imm(5,state);
            rt.branch("alloc_snapshot");
        }
        rt.label("alloc_snapshot");
        rt.subi(31, 31, 256);
        rt.imm(3, rt.STACK_BOTTOM);
        rt.mov(4, 31);
        rt.cmp(4, 3);
        rt.bc(RuntimeArm64.LO, "trap");
        for (int r = 0; r < 31; r++) rt.st(r, 31, r * 8);
        rt.mov(27, 0);
        rt.imm(3, 8);
        rt.madd(26, 27, 3, 31);
        rt.addi(26, 26, 24);
        rt.call("find_free");
        rt.zeroCmp(0);
        rt.bc(RuntimeArm64.NE, "alloc_reuse");
        rt.call("collect_heap");
        rt.call("find_free");
        rt.zeroCmp(0);
        rt.bc(RuntimeArm64.NE, "alloc_reuse");
        rt.add(4, 28, 26);
        rt.imm(5, rt.heapEnd);
        rt.cmp(4, 5);
        rt.bc(RuntimeArm64.HI, rt.kernelHeap?"kernel_heap_oom":"memory_trap");
        if(rt.kernelHeap){
            // Explicitly commit physical pages through the trusted native ABI.
            // No EL1 page fault or allocation is permitted in this helper.
            rt.imm(3,rt.bitmapEnd);rt.ld(5,3,8);
            rt.cmp(4,5);rt.bc(RuntimeArm64.LS,"kernel_heap_ready");
            rt.push(4);rt.mov(0,5);rt.mov(1,4);
            rt.fix("native.kernelHeapGrow",26,0x94000000);
            rt.pop(4);rt.imm(3,rt.bitmapEnd);
            rt.cmp(0,4);rt.bc(RuntimeArm64.LO,"kernel_heap_oom");
            rt.st(0,3,8);rt.label("kernel_heap_ready");
        }else if(rt.elasticHeap){
            // Both reuse and collection have failed. Request all missing blocks
            // together, before publishing any new object header or bump pointer.
            rt.imm(3,rt.bitmapEnd);
            rt.ld(5,3,8);
            rt.cmp(4,5);
            rt.bc(RuntimeArm64.LS,"heap_ready");
            rt.imm(5,rt.HEAP_START+1);
            rt.sub(0,4,5);
            rt.imm(5,1<<21);
            rt.udiv(0,0,5);
            rt.addi(1,0,1); rt.imm(0,250);
            rt.emit(0xd4000081); // SVC 4 returns total committed blocks or zero
            rt.zeroCmp(0);
            rt.bc(RuntimeArm64.EQ,"memory_trap");
            rt.imm(6,rt.HEAP_START);
            rt.madd(5,0,5,6);
            rt.cmp(4,5);
            rt.bc(RuntimeArm64.HI,"memory_trap");
            rt.st(5,3,8);
            rt.label("heap_ready");
        }
        rt.mov(0, 28);
        rt.mov(28, 4);
        rt.st(26, 0, 0);
        rt.branch("alloc_slow_init");
        rt.label("alloc_reuse");
        rt.ld(3, 0, 0);
        rt.sub(4, 3, 26);
        rt.imm(5, 24);
        rt.cmp(4, 5);
        rt.bc(RuntimeArm64.LO, "alloc_slow_init");
        rt.add(5, 0, 26);
        rt.st(4, 5, 0);
        rt.st(31, 5, 8);
        rt.st(26, 0, 0);
        rt.st(7, 5, 16);
        rt.st(5, 6, 0);
        rt.label("alloc_slow_init");
        rt.ld(3, 31, 40);
        rt.st(3, 0, 8);
        rt.st(27, 0, 16);
        rt.ld(4, 0, 0);
        rt.add(4, 0, 4);
        rt.addi(0, 0, 16);
        rt.addi(3, 0, 8);
        rt.label("alloc_slow_zero");
        rt.cmp(3, 4);
        rt.bc(RuntimeArm64.HS, "alloc_slow_done");
        rt.st(31, 3, 0);
        rt.addi(3, 3, 8);
        rt.branch("alloc_slow_zero");
        rt.label("alloc_slow_done");
        rt.st(0, 31, 0);
        for (int r = 0; r < 31; r++)
            if (r != 28)
                rt.ld(r, 31, r * 8);
        rt.addi(31, 31, 256);
        rt.ret();

        if(rt.kernelHeap){
            rt.label("kernel_heap_oom");
            // GC and failed native commit are already finished; discard only
            // the abandoned call frames. raise_string preserves the live x28.
            // No allocation or string concatenation is allowed on this path.
            rt.imm(0,rt.bitmapEnd+16);
            rt.branch("raise_string");
        }

        // A free block's first payload word is its link. x6 points at the
        // incoming link, so a split replaces the node without another walk.
        rt.label("find_free");
        rt.imm(6, rt.bitmapEnd);
        rt.label("find_loop");
        rt.ld(0, 6, 0);
        rt.zeroCmp(0);
        rt.bc(RuntimeArm64.EQ, "find_done");
        rt.ld(3, 0, 0);
        rt.cmp(3, 26);
        rt.bc(RuntimeArm64.HS, "find_take");
        rt.addi(6, 0, 16);
        rt.branch("find_loop");
        rt.label("find_take");
        if(rt.kernelHeap){
            // Preserve the incoming link and old free header until all pages
            // needed by the reused block AND new split header are mapped.
            // For tiny tails alloc_slow_init clears the entire old block.
            rt.push(30);rt.push(6);rt.push(0);
            rt.ld(3,0,0);rt.sub(4,3,26);rt.imm(5,24);rt.cmp(4,5);
            rt.bc(RuntimeArm64.LO,"find_ensure_whole");
            rt.add(1,0,26);rt.addi(1,1,24);rt.branch("find_ensure_call");
            rt.label("find_ensure_whole");rt.add(1,0,3);
            rt.label("find_ensure_call");
            rt.fix("native.kernelHeapEnsure",26,0x94000000);
            rt.mov(5,0);rt.pop(0);rt.pop(6);rt.pop(30);
            rt.zeroCmp(5);rt.bc(RuntimeArm64.NE,"find_ensure_done");
            // Failed preparation left the old free list and mappings intact.
            // A later (already backed) block may still satisfy the request.
            rt.addi(6,0,16);rt.branch("find_loop");
            rt.label("find_ensure_done");
        }
        rt.ld(7, 0, 16);
        rt.st(7, 6, 0);
        rt.label("find_done");
        rt.ret();

        // Conservative non-moving collector. Start bitmap is rebuilt from the
        // trusted block chain. An arbitrary integer resembling an interior pointer
        // can never cause metadata or payload writes.
        rt.label("collect_heap");
        rt.push(30);
        rt.imm(19, rt.BITMAP_START);
        if(rt.elasticHeap){
            // Only starts below x28 can be visited. Clear one word per 512 bytes.
            rt.imm(20,rt.HEAP_START-511);
            rt.sub(20,28,20);
            rt.imm(8,512);
            rt.udiv(20,20,8);
            rt.imm(8,8);
            rt.madd(20,20,8,19);
        } else rt.imm(20, rt.bitmapEnd);
        rt.imm(9, rt.HEAP_START);
        rt.imm(10, 8);
        rt.imm(11, 64);
        rt.imm(12, rt.BITMAP_START);
        rt.imm(13, 1);
        // Clear complete cache lines, then the remaining bitmap words.
        rt.subi(8, 20, 64);
        rt.label("gc_clear_line");
        rt.cmp(19, 8);
        rt.bc(RuntimeArm64.HI, "gc_clear_bitmap");
        for(int off=0;off<64;off+=8)rt.st(31, 19, off);
        rt.addi(19, 19, 64);
        rt.branch("gc_clear_line");
        rt.label("gc_clear_bitmap");
        rt.cmp(19, 20);
        rt.bc(RuntimeArm64.HS, "gc_build_start");
        rt.st(31, 19, 0);
        rt.addi(19, 19, 8);
        rt.branch("gc_clear_bitmap");
        rt.label("gc_build_start");
        rt.imm(19, rt.HEAP_START);
        rt.label("gc_build_loop");
        rt.cmp(19, 28);
        rt.bc(RuntimeArm64.HS, "gc_roots_start");
        rt.ld(20, 19, 0);
        rt.ld(3, 19, 8);
        rt.zeroCmp(3);
        rt.bc(RuntimeArm64.EQ, "gc_build_next");
        rt.addi(0, 19, 16);
        rt.bitmapAddress();
        rt.ld(5, 3, 0);
        rt.orReg(5, 5, 4);
        rt.st(5, 3, 0);
        rt.label("gc_build_next");
        rt.add(19, 19, 20);
        rt.branch("gc_build_loop");

        rt.label("gc_roots_start");
        rt.mov(24, 9); // exclusive end of the highest marked block
        rt.imm(25, rt.MARK_START);
        // collect_heap pushed LR above the 256-byte allocation snapshot.
        // x0 is a length, x3-x5 allocator scratch, x28-x30 heap end, FP, LR.
        // Never trace the unused word at the end of the snapshot.
        for(int reg=1;reg<28;reg++){
            if(reg>=3&&reg<=5)continue;
            rt.ld(0,31,16+8*reg);
            rt.call("mark_pointer");
        }
        rt.addi(19,31,16+256);
        rt.imm(20, rt.STACK_TOP);
        rt.mov(22,29);
        rt.label("gc_roots_loop");
        rt.cmp(19,22);rt.bc(RuntimeArm64.EQ,"gc_frame");
        rt.cmp(19, 20);
        rt.bc(RuntimeArm64.HS, "gc_work");
        rt.ld(0, 19, 0);
        rt.call("mark_pointer");
        rt.addi(19, 19, 8);
        rt.branch("gc_roots_loop");
        frameScanner(rt);
        rt.label("gc_work");
        rt.imm(3, rt.MARK_START);
        rt.cmp(25, 3);
        rt.bc(RuntimeArm64.EQ, "gc_sweep_start");
        rt.subi(25, 25, 8);
        rt.ld(19, 25, 0);
        rt.subi(20, 19, 16);
        rt.ld(21, 20, 0);
        rt.add(20, 20, 21);
        // The header now contains MARK + layout. Skip the sequence length
        // (also the rational tag) or both instance header words. Bound
        // functions may capture another function at offset zero.
        rt.subi(3,19,8);
        rt.ld(3,3,0);
        rt.subi(3,3,MARK+1);
        if(!rt.classes.isEmpty()){
            rt.imm(4,INSTANCE-1);
            rt.cmp(3,4);
            rt.bc(RuntimeArm64.EQ,"gc_instance");
        }
        rt.madd(19,3,10,19);
        rt.label("gc_payload");
        rt.cmp(19, 20);
        rt.bc(RuntimeArm64.HS, "gc_work");
        rt.ld(0, 19, 0);
        rt.call("mark_pointer");
        rt.addi(19, 19, 8);
        rt.branch("gc_payload");

        if(!rt.classes.isEmpty())traceInstances(rt);
        rt.label("gc_sweep_start");
        rt.mov(28, 24); // discard the entire unreachable suffix at once
        rt.imm(19, rt.HEAP_START);
        rt.mov(22, 19); // end of previous live block
        rt.imm(23, rt.bitmapEnd);
        rt.imm(4, MARK+1);
        rt.label("gc_sweep_loop");
        rt.cmp(19, 28);
        rt.bc(RuntimeArm64.HS, "gc_trim");
        rt.ld(20, 19, 0);
        rt.add(21, 19, 20);
        rt.ld(3, 19, 8);
        rt.cmp(3, 4);
        rt.bc(RuntimeArm64.LO, "gc_sweep_next");
        rt.subi(3, 3, MARK);
        rt.st(3, 19, 8);
        rt.cmp(22, 19);
        rt.bc(RuntimeArm64.EQ, "gc_live");
        // Materialize a gap once. Interior headers are no longer reachable
        // from the block chain and never enter the next start bitmap.
        rt.label("gc_first_free");
        rt.sub(3, 19, 22);
        rt.st(3, 22, 0);
        rt.st(31, 22, 8);
        rt.st(22, 23, 0);
        rt.addi(23, 22, 16);
        if(rt.kernelHeap){
            rt.imm(1,4096+24);rt.cmp(3,1);
            rt.bc(RuntimeArm64.LO,"gc_live");
            // The merged free header and link occupy the first 24 bytes;
            // only fully interior pages may disappear. x19..x28 are
            // preserved by the native ABI; the sweep tag in x4 is not.
            rt.addi(0,22,24);rt.mov(1,19);
            rt.fix("native.kernelHeapHole",26,0x94000000);
            rt.zeroCmp(0);rt.bc(RuntimeArm64.EQ,"memory_trap");
            rt.imm(4,MARK+1);
        }else if(rt.elasticHeap){
            // Preserve the free-list header and the adjacent live objects.
            rt.imm(1,4096+24);
            rt.cmp(3,1);
            rt.bc(RuntimeArm64.LO,"gc_live");
            rt.addi(1,22,24);
            rt.mov(2,19);
            rt.imm(0,251);
            rt.emit(0xd4000081);
        }
        rt.label("gc_live");
        rt.mov(22, 21);
        rt.label("gc_sweep_next");
        rt.mov(19, 21);
        rt.branch("gc_sweep_loop");
        rt.label("gc_trim");
        rt.st(31, 23, 0);
        if(rt.kernelHeap){
            // Trim unused trailing pages and the related bitmap/worklist.
            // Interior holes have already been discarded without touching
            // their free headers, and are handled by find_free on reuse.
            rt.mov(0,28);rt.imm(3,rt.bitmapEnd);rt.ld(1,3,8);
            rt.fix("native.kernelHeapTrim",26,0x94000000);
            rt.zeroCmp(0);rt.bc(RuntimeArm64.EQ,"memory_trap");
            rt.imm(3,rt.bitmapEnd);rt.st(0,3,8);
        }else if(rt.elasticHeap){
            rt.mov(1,28);
            rt.imm(2,rt.bitmapEnd);
            rt.ld(2,2,8);
            rt.imm(0,251);
            rt.emit(0xd4000081);
        }
        rt.label("gc_done");
        rt.pop(30);
        rt.ret();

        rt.label("mark_pointer");
        rt.imm(1, rt.HEAP_START + 16);
        rt.cmp(0, 1);
        rt.bc(RuntimeArm64.LO, "mark_done");
        rt.cmp(0, 28);
        rt.bc(RuntimeArm64.HS, "mark_done");
        rt.imm(1, 8);
        rt.udiv(2, 0, 1);
        rt.msub(3, 2, 1, 0);
        rt.zeroCmp(3);
        rt.bc(RuntimeArm64.NE, "mark_done");
        rt.bitmapAddress();
        rt.ld(5, 3, 0);
        rt.andReg(5, 5, 4);
        rt.zeroCmp(5);
        rt.bc(RuntimeArm64.EQ, "mark_done");
        rt.subi(6, 0, 8);
        rt.ld(7, 6, 0);
        // The bitmap excludes free blocks. Only traced payloads enter the worklist.
        rt.imm(2, LEAF);
        rt.cmp(7, 2);
        rt.bc(RuntimeArm64.HI, "mark_done");
        // Include pointer-free blocks even though they skip the worklist.
        rt.cmp(0, 24);
        rt.bc(RuntimeArm64.LO, "mark_below_top");
        rt.subi(24, 0, 16);
        rt.ld(3, 24, 0);
        rt.add(24, 24, 3);
        rt.label("mark_below_top");
        rt.cmp(7, 2);
        rt.addi(2, 7, MARK);
        rt.st(2, 6, 0);
        rt.bc(RuntimeArm64.EQ, "mark_done");
        rt.imm(3, rt.MARK_END);
        rt.cmp(25, 3);
        rt.bc(RuntimeArm64.HS, "memory_trap");
        rt.st(0, 25, 0);
        rt.addi(25, 25, 8);
        rt.label("mark_done");
        rt.ret();
    }
}
