#!/usr/bin/lua
-- DJM OSC bridge for OpenWrt.
--
-- Reads MIDI from a Pioneer DJM mixer (built for the DJM-A9) plugged
-- into the router's USB port, and sends it over the network as OSC so
-- Beat Link Trigger Ultimate can show fader, EQ and crossfader
-- positions. Needs only lua, luaposix and the USB audio kernel module.
--
-- Messages sent (all integers):
--   /djm/cc     channel(1-16) controller(0-127) value(0-127)
--   /djm/note   channel(1-16) note(0-127) velocity(0-127)   (note off = velocity 0)
--   /djm/status "ok" or "no-device", device name, "clock" or "" (once a second)
--               The third value says MIDI clock arrived in the last 2 s:
--               the A9 sends only clock until MIDI ON/OFF is pressed.
--
-- Usage: djm-osc-bridge.lua TARGETS [PORT] [-v]
--   TARGETS  "auto" sends to the broadcast address of the router's LAN
--            (br-lan), so any laptop on the LAN receives it with no
--            setup. Or comma-separated IPv4 addresses.
--   PORT     UDP port the app listens on. Default 9100.
--   -v       print every message, for testing.

local fcntl  = require "posix.fcntl"
local unistd = require "posix.unistd"
local poll   = require "posix.poll"
local socket = require "posix.sys.socket"
local time   = require "posix.time"

local targets_arg = arg[1]
if not targets_arg then
  io.stderr:write("usage: djm-osc-bridge.lua TARGETS [PORT] [-v]\n")
  os.exit(2)
end
local port, verbose = 9100, false
for i = 2, #arg do
  if arg[i] == "-v" then verbose = true else port = tonumber(arg[i]) or port end
end

-- The broadcast address of the LAN bridge, such as 192.168.1.255.
local function lan_broadcast()
  local p = io.popen("ip -4 addr show br-lan 2>/dev/null")
  if not p then return nil end
  local out = p:read("*a") or ""
  p:close()
  return out:match("brd%s+(%d+%.%d+%.%d+%.%d+)")
end

local targets = {}
for item in string.gmatch(targets_arg, "[^,%s]+") do
  local ip = item
  if ip == "auto" then ip = lan_broadcast() or "192.168.1.255" end
  targets[#targets + 1] = { family = socket.AF_INET, addr = ip, port = port }
end

local function log(...)
  if verbose then print(...) end
end

-- OSC encoding (Lua 5.1 has no string.pack).

local function osc_string(s)
  return s .. string.rep("\0", 4 - (#s % 4))
end

local function osc_int(v)
  v = math.floor(v) % 4294967296
  return string.char(math.floor(v / 16777216) % 256, math.floor(v / 65536) % 256,
                     math.floor(v / 256) % 256, v % 256)
end

local function osc_message(address, types, ...)
  local parts = { osc_string(address), osc_string("," .. types) }
  local args = { ... }
  for i = 1, #types do
    local t = types:sub(i, i)
    parts[#parts + 1] = (t == "i") and osc_int(args[i]) or osc_string(tostring(args[i]))
  end
  return table.concat(parts)
end

-- UDP out.

local sock = assert(socket.socket(socket.AF_INET, socket.SOCK_DGRAM, 0))
socket.setsockopt(sock, socket.SOL_SOCKET, socket.SO_BROADCAST, 1)

local function send(packet)
  for _, t in ipairs(targets) do
    local ok, err = socket.sendto(sock, packet, t)
    if not ok then log("send failed to " .. t.addr .. ": " .. tostring(err)) end
  end
end

-- Finding the mixer: the first sound card whose name mentions DJM.

local function find_mixer()
  local f = io.open("/proc/asound/cards", "r")
  if not f then return nil end
  local found
  for line in f:lines() do
    local card, name = line:match("^%s*(%d+)%s+%[.-%]:%s*(.*)$")
    if card and name:find("DJM") then
      found = { path = "/dev/snd/midiC" .. card .. "D0", name = name:gsub("%s+$", "") }
      break
    end
  end
  f:close()
  if found and unistd.access(found.path) then return found end
  return nil
end

-- MIDI parsing with running status. Real-time bytes (clock, active
-- sensing) and system exclusive messages are skipped.

local status, data, expected = nil, {}, 0
local clock_seen = false   -- set when an F8 clock byte arrives, cleared after each heartbeat
local in_sysex = false

local function data_length(s)
  local cmd = s - (s % 16)
  if cmd == 0xC0 or cmd == 0xD0 then return 1 end
  return 2
end

local function handle_message(s, d1, d2)
  local cmd, ch = s - (s % 16), (s % 16) + 1
  if cmd == 0xB0 then
    log("cc", ch, d1, d2)
    send(osc_message("/djm/cc", "iii", ch, d1, d2))
  elseif cmd == 0x90 then
    log("note", ch, d1, d2)
    send(osc_message("/djm/note", "iii", ch, d1, d2))
  elseif cmd == 0x80 then
    log("note off", ch, d1)
    send(osc_message("/djm/note", "iii", ch, d1, 0))
  end
end

local function feed(byte)
  if byte == 0xF8 then clock_seen = true return end  -- clock: only noted for the heartbeat
  if byte >= 0xF8 then return end                    -- other real-time: ignore, keep state
  if byte == 0xF0 then in_sysex = true return end
  if byte == 0xF7 then in_sysex = false return end
  if byte >= 0x80 then
    in_sysex = false
    if byte >= 0xF0 then status = nil return end     -- other system messages
    status, data, expected = byte, {}, data_length(byte)
    return
  end
  if in_sysex or not status then return end
  data[#data + 1] = byte
  if #data == expected then
    handle_message(status, data[1], data[2] or 0)
    data = {}                                        -- running status: keep the status byte
  end
end

-- Main loop.

local function now_ms()
  local t = time.clock_gettime(time.CLOCK_MONOTONIC)
  return t.tv_sec * 1000 + math.floor(t.tv_nsec / 1000000)
end

local fd, device = nil, nil
local last_heartbeat, last_scan = 0, 0

local function close_device()
  if fd then unistd.close(fd) end
  fd, device, status = nil, nil, nil
end

local shown = {}
for _, t in ipairs(targets) do shown[#shown + 1] = t.addr end
print("djm-osc-bridge: sending to " .. table.concat(shown, ",") .. " port " .. port)

while true do
  local t = now_ms()

  if not fd and t - last_scan >= 2000 then
    last_scan = t
    local found = find_mixer()
    if found then
      local opened = fcntl.open(found.path, fcntl.O_RDONLY + fcntl.O_NONBLOCK)
      if opened then
        fd, device = opened, found.name
        print("djm-osc-bridge: reading " .. found.path .. " (" .. device .. ")")
      end
    end
  end

  if t - last_heartbeat >= 1000 then
    last_heartbeat = t
    send(osc_message("/djm/status", "sss", fd and "ok" or "no-device", device or "", clock_seen and "clock" or ""))
    clock_seen = false
  end

  if fd then
    local ready = poll.rpoll(fd, 200)
    if ready and ready > 0 then
      local chunk, err, errno = unistd.read(fd, 256)
      if chunk and #chunk > 0 then
        for i = 1, #chunk do feed(chunk:byte(i)) end
      elseif errno ~= 11 then                          -- 11 = EAGAIN, anything else: unplugged
        print("djm-osc-bridge: mixer went away (" .. tostring(err) .. ")")
        close_device()
      end
    end
  else
    time.nanosleep({ tv_sec = 0, tv_nsec = 200000000 })
  end
end
