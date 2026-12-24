"use strict";
// Invoked by the native renderer only. Input is an argument, never part of this document.
window.kentoDiagram = async function (id, code) {
    window.kentoJob = id;
    window.kentoResult = null;
    const finish = (result) => {
        if (window.kentoJob === id) window.kentoResult = result;
    };
    try {
        if (!window.mermaid) throw new Error("Mermaid");
        mermaid.initialize({
            startOnLoad: false, securityLevel: "strict", theme: "dark",
            htmlLabels: false, flowchart: { htmlLabels: false }, maxTextSize: 30000, maxEdges: 350,
            suppressErrorRendering: true,
            secure: ["securityLevel", "startOnLoad", "maxTextSize", "maxEdges", "htmlLabels", "flowchart", "themeCSS", "secure"]
        });
        // Never run bindFunctions or insert the returned SVG into the page.
        const rendered = await mermaid.render("diagram" + id, code);
        const svg = new DOMParser().parseFromString(rendered.svg, "image/svg+xml").documentElement;
        if (svg.nodeName !== "svg") throw new Error("SVG");
        const box = svg.viewBox.baseVal;
        const w = box.width || parseFloat(svg.getAttribute("width"));
        const h = box.height || parseFloat(svg.getAttribute("height"));
        if (!(w > 0 && h > 0 && isFinite(w + h))) throw new Error("SVG");
        const scale = Math.min(3, 2400 / w, 2400 / h, Math.sqrt(3000000 / (w * h)));
        const width = Math.max(1, Math.round(w * scale));
        const height = Math.max(1, Math.round(h * scale));
        svg.setAttribute("width", String(width));
        svg.setAttribute("height", String(height));
        svg.style.maxWidth = "none";
        svg.style.backgroundColor = "#161619";
        const img = new Image();
        img.src = "data:image/svg+xml;charset=utf-8," + encodeURIComponent(new XMLSerializer().serializeToString(svg));
        await img.decode();
        const canvas = document.createElement("canvas");
        canvas.width = width;
        canvas.height = height;
        const ctx = canvas.getContext("2d");
        ctx.fillStyle = "#161619";
        ctx.fillRect(0, 0, width, height);
        ctx.drawImage(img, 0, 0, width, height);
        finish(canvas.toDataURL("image/png"));
    } catch (error) {
        finish(String(error.message || error).split("\n")[0].slice(0, 180));
    }
};
