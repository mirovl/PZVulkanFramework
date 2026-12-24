-- SPDX-License-Identifier: GPL-3.0-only
require "PZVK/API"

local options = PZAPI.ModOptions:getOptions("PZVKShaders")
if not options or options:getOption("worldRenderer") then return end

options:addTitle("Vulkan world renderer")
local world = options:addTickBox("worldRenderer", "Vulkan world renderer (test, restart required)", false)
local reader = getFileReader("ModOptions.ini", false)
if reader then
    while true do
        local line = reader:readLine()
        if not line then break end
        local value = line:match("^tickbox|PZVKShaders|worldRenderer|([^|]+)$")
        if value then world:setValue(value == "true") end
    end
    reader:close()
end
options:addDescription("Renders supported world geometry in Vulkan and keeps completed results on the GPU where supported. This test mode controls the Vulkan chunk producer and chunk scene while enabled; their separate saved options are ignored. Apply and fully restart the game after changing this option. Some rendering passes still use the existing renderer.")
