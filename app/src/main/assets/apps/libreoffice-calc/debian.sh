# LibreOffice Calc with the GTK 3 interface; launchers of the parts not picked stay hidden.
. ../_libreoffice/parts.sh
packages=(libreoffice-calc libreoffice-gtk3)
tawc_lo_install calc "${packages[@]}"
