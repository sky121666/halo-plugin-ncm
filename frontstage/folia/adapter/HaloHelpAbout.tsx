// AGPL-3.0 · About 网抑云 & AGPL-3.0 §13 corresponding source download section (Settings → Help)

import React from 'react';
import { Download, ExternalLink } from 'lucide-react';
import { CopyButton, Group, Link, Row, type SettingsGroupDef } from '../components/modal/settings/kit';
import { getHaloRuntimeConfig } from './haloApi';

const OSS_GROUP: SettingsGroupDef = { id: 'haloHelpOpenSource', titleKey: '开源许可与对应源码' };

const UPSTREAM_PROJECTS = [
    {
        name: 'Folia Major',
        usage: '独立音乐页界面与歌词播放引擎',
        license: 'AGPL-3.0',
        href: 'https://github.com/chthollyphile/folia-major',
    },
    {
        name: 'NeteaseCloudMusicApiEnhanced',
        usage: '网易云音乐协议与加解密参考',
        license: 'MIT',
        href: 'https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced',
    },
    {
        name: 'KuGouMusicApi',
        usage: '酷狗音乐签名与登录协议参考',
        license: 'MIT',
        href: 'https://github.com/MakcRe/KuGouMusicApi',
    },
    {
        name: 'node-qrcode',
        usage: '同源本地二维码渲染',
        license: 'MIT',
        href: 'https://github.com/soldair/node-qrcode',
    },
    {
        name: 'Halo',
        usage: '插件运行平台与管理后台组件',
        license: 'GPL-3.0',
        href: 'https://github.com/halo-dev/halo',
    },
];

export const HaloHelpAbout: React.FC = () => {
    const cfg = getHaloRuntimeConfig();
    const version = cfg.version;
    const repo = cfg.repositoryUrl;
    const aboutGroup: SettingsGroupDef = { id: 'haloHelpAbout', titleKey: `${cfg.title} · Halo 插件` };
    const defaultHint = '多音源 Halo 音乐插件（网易云 / OpenSubsonic / 飞牛 / QQ / 酷狗），提供独立音乐页、精选歌单、文章卡片与主题播放器。';

    return (
        <div data-halo-help-about>
            <Group def={aboutGroup} bare>
                <Row
                    label={`关于${cfg.title}`}
                    hint={cfg.subtitle || defaultHint}
                />
                <Row label="插件版本">
                    <span className="flex min-w-0 items-center gap-2">
                        <code className="min-w-0 select-text font-mono text-xs text-[color:var(--st-t2)] [overflow-wrap:anywhere]">
                            v{version}
                        </code>
                        <CopyButton text={version} />
                    </span>
                </Row>
                <Row label="项目仓库" hint="sky121666/halo-plugin-ncm（后端 / 后台 / 小播放器为 MIT）">
                    <Link href={repo}>
                        GitHub <ExternalLink size={12} aria-hidden="true" className="inline-block" />
                    </Link>
                </Row>
                <Row label="问题反馈" hint="提交 Issue 时请附上插件版本号与复现步骤。">
                    <Link href={`${repo}/issues`}>
                        GitHub Issues <ExternalLink size={12} aria-hidden="true" className="inline-block" />
                    </Link>
                </Row>
                <Row label="安装与更新">
                    <Link href="https://www.halo.run/store/apps/app-lsaaxitg">
                        Halo 应用市场 <ExternalLink size={12} aria-hidden="true" className="inline-block" />
                    </Link>
                </Row>
            </Group>

            <Group def={OSS_GROUP} bare>
                <Row
                    label="对应源码归档（AGPL-3.0 §13）"
                    hint="内置补丁（upstream.patch）、适配器源码、构建脚本、上游锁定提交与 SHA-256 校验、锁定依赖清单及许可证文本；含上游源码包的完整离线镜像同步附于 GitHub Releases。"
                    tag="AGPL-3.0"
                >
                    <div className="flex flex-wrap items-center gap-2">
                        <a
                            href={cfg.sourceUrl}
                            download="halo-folia-source.tar.gz"
                            className="inline-flex items-center gap-1.5 rounded-md px-2.5 py-1 text-xs font-medium underline underline-offset-4 hover:bg-[var(--st-fill)]"
                        >
                            <Download size={13} aria-hidden="true" />
                            下载适配源码包
                        </a>
                        <Link href={`${repo}/releases`}>
                            完整离线归档 <ExternalLink size={12} aria-hidden="true" className="inline-block" />
                        </Link>
                    </div>
                </Row>
                {UPSTREAM_PROJECTS.map(project => (
                    <Row key={project.name} label={project.name} hint={project.usage} tag={project.license}>
                        <Link href={project.href}>
                            查看上游 <ExternalLink size={12} aria-hidden="true" className="inline-block" />
                        </Link>
                    </Row>
                ))}
            </Group>
        </div>
    );
};

export default HaloHelpAbout;
