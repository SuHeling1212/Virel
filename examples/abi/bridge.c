typedef unsigned long long word;
extern word virel_u64_1_invert(word);
word virel_u64_1_bridge(word x) { return virel_u64_1_invert(x)+1; }
word virel_u64_1_tail(word x) { return virel_u64_1_invert(x); }
