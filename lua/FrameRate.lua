-- SPDX-License-Identifier: GPL-3.0-only
require "OptionScreens/MainOptions"

-- Restore an explicit Uncapped selection when the game resets it on startup.
-- Numeric limits and VSync stay under game control.
if PZVKFrameRateInstalled then return end
PZVKFrameRateInstalled = true
SystemDisabler.setUncappedFPS(true)

local preference = "PZVK-frame-rate.ini"
local reader = getFileReader(preference, false)
if reader then
    local selected = reader:readLine()
    reader:close()
    if selected == "uncapped=true" then
        getPerformance():setFramerateUncapped(true)
    end
end

local function attach(panel)
    local option = panel and panel.gameOptions and panel.gameOptions:get("framerate")
    if not option or option.pzvkFrameRateAttached then return end
    option.pzvkFrameRateAttached = true
    local apply = option.apply
    option.apply = function(self)
        apply(self)
        local writer = getFileWriter(preference, true, false)
        if writer then
            writer:write(getPerformance():isFramerateUncapped() and "uncapped=true\n" or "uncapped=false\n")
            writer:close()
        else
            print("[PZVK] Could not save Uncapped FPS preference; it may reset next launch")
        end
    end
end

local create = MainOptions.create
MainOptions.create = function(self, ...)
    create(self, ...)
    attach(self)
end
attach(MainOptions.instance)
