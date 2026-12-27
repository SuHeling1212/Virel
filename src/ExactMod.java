import java.math.BigInteger;

/** Unsigned constant remainder. No floating point or rounded final answer. */
final class ExactMod {
    static long reciprocal(long d){
        return BigInteger.ONE.shiftLeft(64).divide(BigInteger.valueOf(d)).longValue();
    }
    static void select(RuntimeArm64 a,int dst,int yes,int no,int cond){
        a.emit(0x9a800000|(no<<16)|(cond<<12)|(yes<<5)|dst);
    }
    // x < 2^64, m=floor(2^64/d): x/d - 1 < x*m/2^64 <= x/d.
    // q is exact or one low. Hence x-q*d fits and needs at most one subtraction.
    static void reduce(RuntimeArm64 a,int x,int d,int m,int tmp,int diff){
        a.emit(0x9bc07c00|(m<<16)|(x<<5)|tmp); // UMULH
        a.msub(x,tmp,d,x);
        a.emit(0xeb000000|(d<<16)|(x<<5)|diff); // SUBS sets unsigned no-borrow
        select(a,x,diff,x,RuntimeArm64.HS);
    }
    static void tagged(RuntimeArm64 a,long d){
        String slow=a.fresh("mod_slow"),done=a.fresh("mod_done");
        a.emit(0xf240001f);a.bc(RuntimeArm64.EQ,slow);
        a.zeroCmp(0);a.bc(RuntimeArm64.MI,slow);
        if((d&(d-1))==0){
            a.imm(1,2*d-1);a.andReg(0,0,1);
        }else{
            a.asr1(0,0);a.imm(1,d);a.imm(2,reciprocal(d));
            reduce(a,0,1,2,3,4);a.add(0,0,0);a.addi(0,0,1);
        }
        a.branch(done);
        a.label(slow);a.mov(1,0);a.numberLiteral(d);a.imm(2,1);a.call("num_divrem");
        a.label(done);
    }
}
