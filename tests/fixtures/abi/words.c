typedef unsigned long long word;

word virel_u64_10_weighted(word a, word b, word c, word d, word e,
                           word f, word g, word h, word i, word j) {
    return a+2*b+3*c+4*d+5*e+6*f+7*g+8*h+9*i+10*j;
}

word virel_u64_1_invert(word x) {
    return ~x;
}
long long virel_i64_1_signedWord(long long x) { return x; }
