outer = 30;
hole = 12;
height = 10;
assert(0 < hole && hole < outer, "THESIS_BUSHING_CONTRACT")
    difference() {
        cylinder(d=outer, h=height);
        translate([0, 0, -1]) cylinder(d=hole, h=height+2);
    }
