# LibreOffice Impress. Arch ships the suite as one package; launchers of the parts not picked stay hidden.
. ../_libreoffice/parts.sh
packages=(libreoffice-fresh)
tawc_lo_install impress "${packages[@]}"
