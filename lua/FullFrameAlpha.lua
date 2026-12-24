-- SPDX-License-Identifier: GPL-3.0-only
require "PZVK/API"

local options = PZAPI.ModOptions:getOptions("PZVKShaders")
if not options or options:getOption("fullFrameAlpha") then return end

options:addTitle("Full Vulkan frame alpha")
local alpha = options:addTickBox("fullFrameAlpha", "Full Vulkan frame (up to 1920x1080, restart required)", false)
local reader = getFileReader("ModOptions.ini", false)
if reader then
    while true do
        local line = reader:readLine()
        if not line then break end
        local value = line:match("^tickbox|PZVKShaders|fullFrameAlpha|([^|]+)$")
        if value then alpha:setValue(value == "true") end
    end
    reader:close()
end
options:addDescription("Experimental Vulkan world and interface frame. Above 1920x1080 the game uses native presentation and resumes the full Vulkan frame at a supported resolution. Missing objects, effects or interface elements and incorrect lighting are expected while unsupported passes are added. Apply and fully restart the game after changing this option.")
