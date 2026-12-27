import java.util.Set;

/** Virel source compiled into the target. No host math calls at execution time. */
final class MathLibrary {
    static final Set<String> names=Set.of("math.pi","math.e","math.exp/1","math.ln/1",
        "math.log/1","math.log/2","math.sin/1","math.cos/1","math.tan/1",
        "math.atan/1","math.asin/1","math.acos/1","math.sqrt/2");
    static final String source="""
    namespace math {
        const pi = 3.14159265358979323846
        const e = 2.71828182845904523536
        private const ln2 = 0.69314718055994530942
        private func q(x) { return math.round(x*1000000000000000)/1000000000000000 }
        private func finish(x) { return math.round(x*1000000000000)/1000000000000 }
        func sqrt(x,places) {
            if x<0 or places<0 or places>32 or math.floor(places)!=places { throw "sqrt domain" }
            if x==0 { return 0 }
            scale=10**places
            n=math.floor(x*scale*scale)
            if n==0 { return 0 }
            a=n
            b=math.floor((a+1)/2)
            while b<a {
                a=b
                b=math.floor((a+math.floor(n/a))/2)
            }
            return a/scale
        }
        func exp(x) {
            if math.abs(x)>64 { throw "exp range" }
            k=math.round(x/ln2)
            r=q(x-k*ln2)
            sum=1
            term=1
            i=1
            while i<=16 {
                term=q(term*r/i)
                sum+=term
                i++
            }
            return sum*2**k
        }
        func ln(x) {
            if x<=0 { throw "ln domain" }
            k=0
            while x>=2 { x=x/2; k++; if k>1024 { throw "ln range" } }
            while x<1 { x=x*2; k--; if k< -1024 { throw "ln range" } }
            z=q((x-1)/(x+1))
            y=z
            sum=0
            i=1
            while i<=35 {
                sum+=q(y/i)
                y=q(y*z*z)
                i+=2
            }
            return finish(2*sum+k*ln2)
        }
        func log(x) { return log(x,10) }
        func log(x,base) {
            d=ln(base)
            if d==0 { throw "log base" }
            return finish(ln(x)/d)
        }
        private func trig(x,cosine) {
            if math.abs(x)>1000000 { throw "angle range" }
            x=q(x-2*pi*math.round(x/(2*pi)))
            t=x
            i=2
            if cosine { t=1; i=1 }
            total=t
            while i<=30 {
                t=q(-t*x*x/(i*(i+1)))
                total+=t
                i+=2
            }
            return total
        }
        func sin(x) { return finish(trig(x,false)) }
        func cos(x) { return finish(trig(x,true)) }
        func tan(x) {
            c=trig(x,true)
            if math.abs(c)<0.000000000001 { throw "tan pole" }
            return finish(trig(x,false)/c)
        }
        func atan(x) {
            neg=x<0
            x=math.abs(x)
            invert=x>1
            if invert { x=1/x }
            offset=0
            if x>0.414 { x=(x-1)/(x+1); offset=pi/4 }
            x=q(x)
            t=x
            total=0
            i=1
            while i<=43 {
                total+=q(t/i)
                t=q(-t*x*x)
                i+=2
            }
            total+=offset
            if invert { total=pi/2-total }
            if neg { total= -total }
            return finish(total)
        }
        func asin(x) {
            if math.abs(x)>1 { throw "asin domain" }
            if math.abs(x)==1 { return finish(x*pi/2) }
            return atan(x/sqrt(1-x*x,24))
        }
        func acos(x) { return finish(pi/2-asin(x)) }
    }
    """;
}
