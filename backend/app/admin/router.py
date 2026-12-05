from __future__ import annotations

from pathlib import Path
from typing import Annotated, Optional

from fastapi import APIRouter, Cookie, Depends, Form, Request, status
from fastapi.responses import HTMLResponse, RedirectResponse
from fastapi.templating import Jinja2Templates
from sqlalchemy import delete, func, select
from sqlalchemy.ext.asyncio import AsyncSession

from app.auth.security import create_token, hash_password, resolve_active_user, verify_password
from app.config import get_settings
from app.db import get_session, next_faq_version
from app.faq.router import _normalize_shortcut, _reindex_utterances
from app.faq.search import recall_faqs
from app.integrations.anychat import detect_handover_trigger, split_into_human_bubbles
from app.models import (
    ActiveConversation,
    Brand,
    Faq,
    PronunciationRule,
    UsageEvent,
    User,
    VoicePersona,
    utcnow,
)
from app.voice.router import resolve_persona, synthesize_ogg_clip

TEMPLATES_DIR = Path(__file__).resolve().parent / "templates"
templates = Jinja2Templates(directory=str(TEMPLATES_DIR))
router = APIRouter(tags=["admin-ui"])


async def _get_admin_from_cookie(
    session: AsyncSession,
    admin_session: Optional[str],
) -> Optional[User]:
    if not admin_session:
        return None
    try:
        user = await resolve_active_user(admin_session, "access", session)
        return user if user.role == "admin" else None
    except Exception:
        return None


async def _common_stats(session: AsyncSession, brand_id: str) -> dict:
    faq_cnt = (
        await session.execute(
            select(func.count(Faq.id)).where(Faq.brand_id == brand_id, Faq.is_deleted.is_(False))
        )
    ).scalar_one()
    user_cnt = (
        await session.execute(
            select(func.count(User.id)).where(User.default_brand_id == brand_id, User.is_active.is_(True))
        )
    ).scalar_one()
    persona_cnt = (
        await session.execute(
            select(func.count(VoicePersona.id)).where(
                VoicePersona.brand_id == brand_id, VoicePersona.is_active.is_(True)
            )
        )
    ).scalar_one()
    conv_cnt = (
        await session.execute(
            select(func.count(ActiveConversation.id)).where(ActiveConversation.brand_id == brand_id)
        )
    ).scalar_one()
    event_cnt = (
        await session.execute(select(func.count(UsageEvent.id)).where(UsageEvent.brand_id == brand_id))
    ).scalar_one()
    brand = (await session.execute(select(Brand).where(Brand.id == brand_id))).scalar_one()
    return {
        "brand": brand,
        "faq_cnt": faq_cnt,
        "user_cnt": user_cnt,
        "persona_cnt": persona_cnt,
        "conv_cnt": conv_cnt,
        "event_cnt": event_cnt,
    }


@router.get("/", include_in_schema=False)
async def root_redirect():
    return RedirectResponse(url="/admin", status_code=status.HTTP_302_FOUND)


@router.get("/admin/login", response_class=HTMLResponse)
async def admin_login_page(request: Request, error: Optional[str] = None):
    return templates.TemplateResponse(request, "login.html", {"error": error})


@router.post("/admin/login")
async def admin_login_submit(
    request: Request,
    session: Annotated[AsyncSession, Depends(get_session)],
    email: str = Form(...),
    password: str = Form(...),
):
    user = (
        await session.execute(select(User).where(User.email == email.strip().lower()))
    ).scalar_one_or_none()
    if user is None or not user.is_active or user.role != "admin" or not verify_password(password, user.password_hash):
        return templates.TemplateResponse(
            request,
            "login.html",
            {"error": "Email/password salah atau bukan akun Admin."},
            status_code=status.HTTP_401_UNAUTHORIZED,
        )
    tok = create_token(user, "access")
    resp = RedirectResponse(url="/admin", status_code=status.HTTP_303_SEE_OTHER)
    resp.set_cookie("admin_session", tok, httponly=True, samesite="lax", max_age=3600 * 8)
    return resp


@router.post("/admin/logout")
async def admin_logout():
    resp = RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)
    resp.delete_cookie("admin_session")
    return resp


@router.get("/admin", response_class=HTMLResponse)
async def admin_faqs_page(
    request: Request,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    q: str = "",
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    stats = await _common_stats(session, admin.default_brand_id)
    stmt = select(Faq).where(Faq.brand_id == admin.default_brand_id, Faq.is_deleted.is_(False))
    if q.strip():
        like = f"%{q.strip()}%"
        stmt = stmt.where(
            Faq.shortcut.ilike(like) | Faq.title.ilike(like) | Faq.answer_text.ilike(like)
        )
    faqs = (await session.execute(stmt.order_by(Faq.category.asc(), Faq.shortcut.asc()))).scalars().all()
    return templates.TemplateResponse(
        request,
        "faqs.html",
        {"active_tab": "faqs", "admin": admin, "faqs": faqs, "q": q, **stats},
    )


@router.post("/admin/faqs/create")
async def admin_faq_create(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    shortcut: str = Form(...),
    category: str = Form(...),
    title: str = Form(...),
    answer_text: str = Form(...),
    utterances: str = Form(default=""),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    norm_sc = _normalize_shortcut(shortcut)
    existing = (
        await session.execute(
            select(Faq).where(Faq.brand_id == admin.default_brand_id, Faq.shortcut == norm_sc)
        )
    ).scalar_one_or_none()
    ver = await next_faq_version(session, admin.default_brand_id)
    if existing is None:
        faq = Faq(
            brand_id=admin.default_brand_id,
            shortcut=norm_sc,
            category=category.strip().lower(),
            title=title.strip(),
            answer_text=answer_text.strip(),
            version=ver,
            is_deleted=False,
            updated_by=admin.id,
        )
        session.add(faq)
        await session.flush()
    else:
        faq = existing
        faq.category = category.strip().lower()
        faq.title = title.strip()
        faq.answer_text = answer_text.strip()
        faq.is_deleted = False
        faq.version = ver
        faq.updated_by = admin.id
        faq.updated_at = utcnow()

    utt_list = [line.strip() for line in utterances.splitlines() if line.strip()]
    await _reindex_utterances(session, faq, utt_list)
    await session.commit()
    return RedirectResponse(url="/admin", status_code=status.HTTP_303_SEE_OTHER)


@router.post("/admin/faqs/{faq_id}/delete")
async def admin_faq_delete(
    faq_id: str,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    faq = (
        await session.execute(select(Faq).where(Faq.id == faq_id, Faq.brand_id == admin.default_brand_id))
    ).scalar_one_or_none()
    if faq is not None:
        faq.is_deleted = True
        faq.version = await next_faq_version(session, admin.default_brand_id)
        faq.updated_by = admin.id
        faq.updated_at = utcnow()
        await session.commit()
    return RedirectResponse(url="/admin", status_code=status.HTTP_303_SEE_OTHER)


@router.post("/admin/partials/recall-test", response_class=HTMLResponse)
async def admin_recall_test_partial(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    query: str = Form(...),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return HTMLResponse("<div class='text-rose-400 text-sm'>Sesi habis, silakan login ulang.</div>", status_code=401)

    cands, ms = await recall_faqs(session, admin.default_brand_id, query, top_k=3)
    items_html = []
    for idx, c in enumerate(cands, 1):
        pct = int(round(c.score * 100))
        items_html.append(
            f"<div class='p-3 rounded-lg bg-slate-900 border border-slate-700'>"
            f"<div class='flex items-center justify-between text-xs mb-1'>"
            f"<span class='font-mono text-emerald-400'>#{idx} {c.shortcut}</span>"
            f"<span class='px-2 py-0.5 rounded bg-emerald-500/20 text-emerald-300'>{pct}% ({c.match_reason})</span>"
            f"</div>"
            f"<div class='font-semibold text-sm text-white'>{c.title}</div>"
            f"<p class='text-xs text-slate-300 mt-1'>{c.answer_text}</p>"
            f"</div>"
        )
    header = f"<div class='text-xs text-slate-400 mb-2'>Latency: <strong class='text-emerald-300'>{ms} ms</strong> — Zero-PII (query tidak disimpan)</div>"
    return HTMLResponse(header + "<div class='space-y-2'>" + "".join(items_html) + "</div>")


@router.get("/admin/voice", response_class=HTMLResponse)
async def admin_voice_page(
    request: Request,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    stats = await _common_stats(session, admin.default_brand_id)
    personas = (
        await session.execute(
            select(VoicePersona).where(VoicePersona.brand_id == admin.default_brand_id).order_by(VoicePersona.code)
        )
    ).scalars().all()
    rules = (
        await session.execute(
            select(PronunciationRule)
            .where(PronunciationRule.brand_id == admin.default_brand_id)
            .order_by(PronunciationRule.priority.asc())
        )
    ).scalars().all()
    return templates.TemplateResponse(
        request,
        "voice.html",
        {"active_tab": "voice", "admin": admin, "personas": personas, "rules": rules, **stats},
    )


@router.post("/admin/voice/pronunciation/create")
async def admin_pronunciation_create(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    source_term: str = Form(...),
    spoken_form: str = Form(...),
    priority: int = Form(default=50),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    session.add(
        PronunciationRule(
            brand_id=admin.default_brand_id,
            source_term=source_term.strip(),
            spoken_form=spoken_form.strip(),
            is_regex=False,
            priority=priority,
        )
    )
    await session.commit()
    return RedirectResponse(url="/admin/voice", status_code=status.HTTP_303_SEE_OTHER)


@router.post("/admin/voice/pronunciation/{rule_id}/delete")
async def admin_pronunciation_delete(
    rule_id: str,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    await session.execute(
        delete(PronunciationRule).where(
            PronunciationRule.id == rule_id, PronunciationRule.brand_id == admin.default_brand_id
        )
    )
    await session.commit()
    return RedirectResponse(url="/admin/voice", status_code=status.HTTP_303_SEE_OTHER)


@router.post("/admin/partials/tts-test", response_class=HTMLResponse)
async def admin_tts_test_partial(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    text: str = Form(...),
    persona_id: Optional[str] = Form(default=None),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return HTMLResponse("<div class='text-rose-400 text-sm'>Sesi habis.</div>", status_code=401)

    persona = await resolve_persona(session, admin.default_brand_id, persona_id or None)
    clip, norm, provider, hit, ms = await synthesize_ogg_clip(
        session=session,
        brand_id=admin.default_brand_id,
        user_id=admin.id,
        raw_text=text,
        persona=persona,
    )
    url = f"/api/v1/voice/audio/{clip.id}.ogg"
    return HTMLResponse(
        f"<div class='p-4 rounded-xl bg-slate-900 border border-slate-700 space-y-2'>"
        f"<div class='flex items-center justify-between text-xs text-slate-400'>"
        f"<span>Provider: <strong class='text-pink-400'>{provider}</strong> ({persona.label})</span>"
        f"<span>{clip.duration_ms/1000:.1f}s | {ms} ms | cache={'HIT' if hit else 'MISS'}</span>"
        f"</div>"
        f"<div class='text-xs text-slate-300'><span class='text-slate-500'>Normalized ID:</span> {norm}</div>"
        f"<audio controls src='{url}' class='w-full mt-2'></audio>"
        f"</div>"
    )


@router.get("/admin/users", response_class=HTMLResponse)
async def admin_users_page(
    request: Request,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    stats = await _common_stats(session, admin.default_brand_id)
    users = (
        await session.execute(
            select(User).where(User.default_brand_id == admin.default_brand_id).order_by(User.created_at.desc())
        )
    ).scalars().all()
    return templates.TemplateResponse(
        request,
        "users.html",
        {"active_tab": "users", "admin": admin, "users": users, **stats},
    )


@router.post("/admin/users/create")
async def admin_user_create(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    email: str = Form(...),
    full_name: str = Form(...),
    password: str = Form(...),
    role: str = Form(default="cs"),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    norm_email = email.strip().lower()
    exists = (await session.execute(select(User).where(User.email == norm_email))).scalar_one_or_none()
    if exists is None:
        session.add(
            User(
                email=norm_email,
                full_name=full_name.strip(),
                password_hash=hash_password(password),
                role=role if role in ("admin", "cs") else "cs",
                default_brand_id=admin.default_brand_id,
                is_active=True,
                token_version=1,
            )
        )
        await session.commit()
    return RedirectResponse(url="/admin/users", status_code=status.HTTP_303_SEE_OTHER)


@router.post("/admin/users/{user_id}/toggle")
async def admin_user_toggle(
    user_id: str,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    u = (
        await session.execute(
            select(User).where(User.id == user_id, User.default_brand_id == admin.default_brand_id)
        )
    ).scalar_one_or_none()
    if u is not None and u.id != admin.id:
        u.is_active = not u.is_active
        u.token_version += 1
        await session.commit()
    return RedirectResponse(url="/admin/users", status_code=status.HTTP_303_SEE_OTHER)


@router.get("/admin/anychat", response_class=HTMLResponse)
async def admin_anychat_page(
    request: Request,
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return RedirectResponse(url="/admin/login", status_code=status.HTTP_303_SEE_OTHER)

    stats = await _common_stats(session, admin.default_brand_id)
    convs = (
        await session.execute(
            select(ActiveConversation)
            .where(ActiveConversation.brand_id == admin.default_brand_id)
            .order_by(ActiveConversation.last_inbound_at.desc())
            .limit(20)
        )
    ).scalars().all()
    settings = get_settings()
    return templates.TemplateResponse(
        request,
        "anychat.html",
        {
            "active_tab": "anychat",
            "admin": admin,
            "convs": convs,
            "public_base_url": settings.public_base_url,
            "wa_configured": bool(settings.wa_cloud_phone_number_id and settings.wa_cloud_access_token),
            "anychat_configured": bool(settings.anychat_api_base_url and settings.anychat_api_key),
            **stats,
        },
    )


@router.post("/admin/partials/anychat-sim", response_class=HTMLResponse)
async def admin_anychat_sim_partial(
    session: Annotated[AsyncSession, Depends(get_session)],
    admin_session: Annotated[Optional[str], Cookie()] = None,
    message: str = Form(...),
):
    admin = await _get_admin_from_cookie(session, admin_session)
    if admin is None:
        return HTMLResponse("<div class='text-rose-400 text-sm'>Sesi habis.</div>", status_code=401)

    cands, ms = await recall_faqs(session, admin.default_brand_id, message, top_k=3)
    top = cands[0] if cands else None
    reason = detect_handover_trigger(message, top.category if top else None, top.score if top else 0.0)
    if reason or top is None:
        return HTMLResponse(
            f"<div class='p-4 rounded-xl bg-amber-500/10 border border-amber-500/40'>"
            f"<div class='text-xs font-semibold text-amber-300'>ACTION: HANDOVER TO HUMAN CS ({reason}) — {ms} ms</div>"
            f"<p class='text-xs text-slate-300 mt-1'>Bot otomatis diam dan chat dialihkan ke Live Chat AnyChat.one untuk dibalas CS dengan Smart Keyboard.</p>"
            f"</div>"
        )
    bubbles = split_into_human_bubbles(top.answer_text)
    bub_html = "".join(
        f"<div class='p-2.5 rounded-lg bg-emerald-600/20 border border-emerald-500/30 text-xs text-slate-100'>"
        f"<span class='text-emerald-300 font-mono'>[+{b['delay_seconds']}s]</span> {b['text']}</div>"
        for b in bubbles
    )
    return HTMLResponse(
        f"<div class='p-4 rounded-xl bg-slate-900 border border-emerald-500/40 space-y-2'>"
        f"<div class='text-xs font-semibold text-emerald-300'>ACTION: HUMANIZED AUTO-REPLY ({top.shortcut}, conf {int(top.score*100)}%, {ms} ms)</div>"
        f"{bub_html}</div>"
    )
