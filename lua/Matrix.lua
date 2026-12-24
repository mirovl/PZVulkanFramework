-- SPDX-License-Identifier: GPL-3.0-only
-- Column-major matrices. Column vectors, right-handed view space, clip Z = -1..1.
local M = {}
local function finite(value) return type(value) == "number" and value == value and math.abs(value) < math.huge end
function M.identity() return {1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1} end
function M.multiply(a, b)
    if type(a) ~= "table" or type(b) ~= "table" or #a ~= 16 or #b ~= 16 then return nil, "Expected two 4x4 matrices" end
    for i = 1, 16 do if not finite(a[i]) or not finite(b[i]) then return nil, "Matrix values must be finite" end end
    local out = {}
    for col = 0, 3 do
        for row = 0, 3 do
            local value = 0
            for k = 0, 3 do value = value + a[k*4+row+1] * b[col*4+k+1] end
            if not finite(value) then return nil, "Matrix overflow" end
            out[col*4+row+1] = value
        end
    end
    return out
end
function M.translation(x, y, z)
    if not finite(x) or not finite(y) or not finite(z) then return nil, "Translation must be finite" end
    local out = M.identity(); out[13], out[14], out[15] = x, y, z; return out
end
function M.scale(x, y, z)
    if not finite(x) or not finite(y) or not finite(z) then return nil, "Scale must be finite" end
    local out = M.identity(); out[1], out[6], out[11] = x, y, z; return out
end
function M.rotationY(radians)
    if not finite(radians) then return nil, "Angle must be finite radians" end
    local c, s = math.cos(radians), math.sin(radians)
    return {c,0,-s,0, 0,1,0,0, s,0,c,0, 0,0,0,1}
end
function M.rotationX(radians)
    if not finite(radians) then return nil, "Angle must be finite radians" end
    local c, s = math.cos(radians), math.sin(radians)
    return {1,0,0,0, 0,c,s,0, 0,-s,c,0, 0,0,0,1}
end
function M.perspective(verticalFov, aspect, near, far)
    if not finite(verticalFov) or not finite(aspect) or not finite(near) or not finite(far) or verticalFov <= 0 or verticalFov >= math.pi or aspect <= 0 or near <= 0 or far <= near then return nil, "Invalid perspective arguments (FOV is radians)" end
    local f = 1 / math.tan(verticalFov / 2)
    return {f/aspect,0,0,0, 0,f,0,0, 0,0,(far+near)/(near-far),-1, 0,0,2*far*near/(near-far),0}
end
return M
