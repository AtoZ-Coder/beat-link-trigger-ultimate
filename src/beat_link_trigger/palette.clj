(ns beat-link-trigger.palette
  "The Beat Link Trigger Ultimate color palette, taken from the app
  icon. Color means state: green for playing, sending or on-air, amber
  for waiting or tempo master, red for problems, the playhead and the
  remaining time. The dark backgrounds are pure black so OLED screens
  switch those pixels off, which saves power, keeps the screen from
  glowing in a dark booth, and avoids burn-in from bright static
  panels."
  (:import [java.awt Color]))

(def black "Pure black, the OLED background." (Color. 0 0 0))
(def surface "Slightly raised surfaces: fields, menus, alternate rows." (Color. 0x0B 0x0F 0x1C))
(def card "Player row cards on the Waveforms tab." (Color. 0x14 0x17 0x1C))
(def card-edge "Edge of a player row card." (Color. 0x23 0x28 0x30))
(def chrome "Window background around the cards." (Color. 0x0D 0x0F 0x12))
(def outline "Borders, separators and idle outlines." (Color. 0x1F 0x28 0x47))
(def text "Primary text on black." (Color. 0xE6 0xEA 0xF2))
(def muted "Secondary text and labels." (Color. 0x7C 0x86 0xA3))
(def blue "Signal blue: accent, links, selection, waveform lows." (Color. 0x26 0x76 0xFF))
(def light-blue "Signal blue lightened for text on black." (Color. 0x6F 0xA3 0xFF))
(def amber "Amber: tempo master, waiting, reconnecting, waveform mids." (Color. 0xFF 0x9B 0x23))
(def red "Playhead red: problems, on-air outline, remaining time." (Color. 0xFF 0x30 0x50))
(def soft-red "Red tint for remaining-time text." (Color. 0xFF 0xB3 0xBF))
(def green "OK green: playing, trigger active, sending." (Color. 0x2B 0xD4 0x7D))

(defn hex
  "Formats a color as `#RRGGBB`, for FlatLaf properties."
  [^Color c]
  (format "#%02X%02X%02X" (.getRed c) (.getGreen c) (.getBlue c)))

(def oled-dark-defaults
  "FlatLaf property overrides that turn FlatDarkLaf into the true-black
  Ultimate theme."
  (let [black   (hex black)
        surface (hex surface)
        outline (hex outline)
        raised  "#111731"
        popup   "#05070F"]
    {"@background"                      black
     "@foreground"                      (hex text)
     "@accentColor"                     (hex blue)
     "@selectionBackground"             "#1C4FB8"
     "@selectionForeground"             "#FFFFFF"
     "@selectionInactiveBackground"     outline
     "Panel.background"                 black
     "RootPane.background"              black
     "TitlePane.background"             black
     "Viewport.background"              black
     "ScrollPane.background"            black
     "List.background"                  black
     "Table.background"                 black
     "Tree.background"                  black
     "TabbedPane.background"            black
     "MenuBar.background"               black
     "Menu.background"                  black
     "PopupMenu.background"             popup
     "MenuItem.background"              popup
     "CheckBoxMenuItem.background"      popup
     "RadioButtonMenuItem.background"   popup
     "PopupMenu.borderColor"            outline
     "Separator.foreground"             outline
     "Component.borderColor"            outline
     "Component.disabledBorderColor"    outline
     "Component.focusColor"             (hex blue)
     "Component.focusedBorderColor"     (hex blue)
     "TextField.background"             surface
     "FormattedTextField.background"    surface
     "PasswordField.background"         surface
     "TextArea.background"              popup
     "TextPane.background"              popup
     "EditorPane.background"            popup
     "Spinner.background"               surface
     "ComboBox.background"              surface
     "ComboBox.buttonBackground"        surface
     "ComboBox.popupBackground"         popup
     "Button.background"                raised
     "Button.borderColor"               outline
     "Button.default.background"        (hex blue)
     "Button.default.foreground"        "#FFFFFF"
     "CheckBox.icon.background"         surface
     "CheckBox.icon.borderColor"        outline
     "RadioButton.icon.background"      surface
     "ScrollBar.track"                  black
     "ScrollBar.thumb"                  outline
     "ScrollBar.hoverThumbColor"        "#2B3866"
     "ProgressBar.foreground"           (hex blue)
     "ProgressBar.background"           surface
     "Slider.thumbColor"                (hex blue)
     "Slider.trackValueColor"           (hex blue)
     "Slider.trackColor"                outline
     "ToolTip.background"               surface
     "ToolTip.foreground"               (hex text)
     "Label.disabledForeground"         (hex muted)}))

(def light-defaults
  "FlatLaf property overrides for the light Ultimate theme: stock
  FlatLaf light with the icon's blue as accent."
  {"@accentColor" (hex blue)})
