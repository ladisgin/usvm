// Continuous a and b range over [0, 90] degrees. The flag f takes both Boolean values.
function sum_ok(a) = sin(a) + cos(a) < 1.5;
function rounded_sum(a) = sin(a) + cos(a) < 1.4142135623730951;
function circle_roundoff(a) = sin(a)*sin(a) + cos(a)*cos(a) <= 1;
function different_inputs(a,b) = sin(a) + cos(b) < 1.5;
function different_offsets(a) = sin(a) + cos(90-a) < 1.5;
function mixed_finite(a,f) = sin(a) + cos(f ? 90-a : a) < 1.5;

// x ranges over [0, 1]. Changing the boundary makes x=0.5 a counterexample.
function conditioned(x) = x*2 < 1 ? x*4 < 2.01 : x*4 > 1.99;
function reachable(x) = x*2 < 1 ? x*4 < 2.01 : x*4 > 2.00;
function strip(x) = x*4 > 1.38 ? x*4 >= 1.42 : true;

// Use [0.1, 0.2] for rounded_offset and [1, 2] for the other two functions.
function rounded_offset(x) = x*3*5 - x*15 == 0;
function lost_bit(x) = (x+9007199254740992)-9007199254740992 == x;
function interior(x) = x*3 != 5;

module blocked(a) {
    if (12*sin(a) > 10 && 12*cos(a) > 10)
        assert(false, "unreachable");
    cube(1);
}
module allowed(a) {
    if (12*sin(a) > 8 && 12*cos(a) > 8)
        assert(false, "reachable");
    cube(1);
}

// The probe [1.5, 2] x [0.25, 0.75]^2 lies outside the unit cube.
module plate(a) {
    if (sin(a)+cos(a) >= 1.5) cube(3); else cube(1);
}
module mixed_plate(a) {
    if (sin(a)+cos(a) >= 1.4) cube(3); else cube(1);
}
