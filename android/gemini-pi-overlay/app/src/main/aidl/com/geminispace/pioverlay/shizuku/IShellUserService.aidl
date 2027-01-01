package com.geminispace.pioverlay.shizuku;

interface IShellUserService {
    void destroy() = 16777114;
    String exec(String command) = 1;
}
