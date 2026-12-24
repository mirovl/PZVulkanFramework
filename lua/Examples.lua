-- SPDX-License-Identifier: GPL-3.0-only
require "PZVK/API"

local function add(def)
    def.modId = "PZVulkanFramework"
    local id, err = PZVK.registerEffect(def)
    if not id then print("[PZVK examples] " .. tostring(err)) end
end
add({id = "color", name = "Color grading", category = "visual_overhaul", order = 0,
    parameters = {{id = "saturation", name = "Saturation", min = 0, max = 2, default = 1, step = 0.05}, {id = "exposure", name = "Exposure", min = 0.25, max = 2, default = 1, step = 0.05}},
    source = [[vec4 effect(vec2 uv, vec4 color) {
        float grey = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
        return vec4(mix(vec3(grey), color.rgb, parameter(0)) * parameter(1), color.a);
    }]]})
add({id = "vignette", name = "Vignette", order = 100,
    parameters = {{id = "strength", name = "Strength", min = 0, max = 1, default = 0.25, step = 0.05}},
    source = [[vec4 effect(vec2 uv, vec4 color) {
        vec2 p = uv * 2.0 - 1.0;
        return vec4(color.rgb * (1.0 - parameter(0) * smoothstep(0.2, 1.4, length(p))), color.a);
    }]]})
add({id = "grain", name = "Film grain", order = 200,
    parameters = {{id = "strength", name = "Strength", min = 0, max = 0.15, default = 0.025, step = 0.005}},
    source = [[vec4 effect(vec2 uv, vec4 color) {
        float noise = fract(sin(dot(floor(uv * resolution()) + floor(timeSeconds() * 24.0), vec2(12.9898, 78.233))) * 43758.5453) - 0.5;
        return vec4(color.rgb + noise * parameter(0), color.a);
    }]]})
