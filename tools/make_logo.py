from PIL import Image, ImageDraw, ImageFont
import os
S=1024
def grad():
    im=Image.new("RGB",(S,S))
    px=im.load()
    for y in range(S):
        for x in range(S):
            t=(x+y)/(2*S)
            px[x,y]=(int(124+(24-124)*t),int(58+(140-58)*t),int(237+(255-237)*t))
    return im
def bubble(size, scale):
    im=Image.new("RGBA",(size,size),(0,0,0,0))
    d=ImageDraw.Draw(im)
    c=size/2
    w=size*scale
    box=(c-w/2,c-w*0.42,c+w/2,c+w*0.30)
    d.rounded_rectangle(box,radius=w*0.22,fill="white")
    # tail
    d.polygon([(c-w*0.22,c+w*0.26),(c-w*0.40,c+w*0.46),(c-w*0.05,c+w*0.28)],fill="white")
    f=ImageFont.truetype("/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",int(w*0.50))
    d.text((c,c-w*0.06),"M",font=f,anchor="mm",fill=(110,50,220))
    return im
bg=grad()
full=bg.convert("RGBA"); full.alpha_composite(bubble(S,0.62))
fg=bubble(S,0.50)
rnd=Image.new("RGBA",(S,S),(0,0,0,0)); m=Image.new("L",(S,S),0); ImageDraw.Draw(m).ellipse((0,0,S-1,S-1),fill=255); rnd.paste(full,(0,0),m)
# rounded-square legacy icon
sq=Image.new("RGBA",(S,S),(0,0,0,0)); m2=Image.new("L",(S,S),0); ImageDraw.Draw(m2).rounded_rectangle((0,0,S-1,S-1),radius=S*0.22,fill=255); sq.paste(full,(0,0),m2)
out="../app/res"
dens={"mdpi":(48,108),"hdpi":(72,162),"xhdpi":(96,216),"xxhdpi":(144,324),"xxxhdpi":(192,432)}
for k,(l,a) in dens.items():
    d=f"{out}/mipmap-{k}"; os.makedirs(d,exist_ok=True)
    sq.resize((l,l),Image.LANCZOS).save(f"{d}/ic_launcher.png")
    rnd.resize((l,l),Image.LANCZOS).save(f"{d}/ic_launcher_round.png")
    fg.resize((a,a),Image.LANCZOS).save(f"{d}/icon_foreground.png")
    bg.resize((a,a),Image.LANCZOS).convert("RGBA").save(f"{d}/icon_background_clip.png")
full.convert("RGB").resize((512,512),Image.LANCZOS).save("../logo-512.png")
