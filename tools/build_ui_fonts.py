#!/usr/bin/env python3
"""Create static Onest weights from the bundled OFL variable font for Java AWT."""

from pathlib import Path

from fontTools.ttLib import TTFont
from fontTools.varLib.instancer import instantiateVariableFont

ROOT = Path(__file__).resolve().parents[1]
FONT_DIR = ROOT / "src/main/resources/assets/spotify-panel/fonts"
SOURCE = FONT_DIR / "Onest-Variable.ttf"

WEIGHTS = {
    "Onest-Regular.ttf": 400,
    "Onest-Medium.ttf": 500,
    "Onest-SemiBold.ttf": 600,
    "Onest-Bold.ttf": 700,
}


def main() -> None:
    if not SOURCE.is_file():
        raise FileNotFoundError(f"Bundled Onest variable font is missing: {SOURCE}")

    for output_name, weight in WEIGHTS.items():
        font = TTFont(SOURCE)
        instance = instantiateVariableFont(font, {"wght": weight}, inplace=True)
        instance.save(FONT_DIR / output_name)
        instance.close()
        print(f"Generated {output_name} (wght={weight})")


if __name__ == "__main__":
    main()
