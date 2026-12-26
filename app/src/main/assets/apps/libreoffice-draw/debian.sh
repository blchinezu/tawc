# LibreOffice Draw with the GTK 3 interface; launchers of the parts not picked stay hidden.
. ../_libreoffice/parts.sh
packages=(libreoffice-draw libreoffice-gtk3)
tawc_lo_install draw "${packages[@]}"
