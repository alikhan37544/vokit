package main

import (
	"context"
	"errors"
	"flag"
	"path/filepath"

	"vivolinux/internal/service"
	"vivolinux/internal/workspace"
)

const workspaceUsage = "usage: vivolinux workspace serve [--socket PATH] [--serial SERIAL] [--jar PATH] | workspace pair --endpoint HOST:PORT --code CODE"

func runWorkspace(ctx context.Context, args []string) error {
	if len(args) == 0 {
		return errors.New(workspaceUsage)
	}
	if args[0] == "pair" {
		flags := flag.NewFlagSet("workspace pair", flag.ContinueOnError)
		endpoint := flags.String("endpoint", "", "wireless debugging pairing IP:port shown on the phone")
		code := flags.String("code", "", "six-digit wireless debugging pairing code")
		if err := flags.Parse(args[1:]); err != nil {
			if errors.Is(err, flag.ErrHelp) {
				return nil
			}
			return err
		}
		if flags.NArg() != 0 {
			return errors.New("workspace pair takes flags only")
		}
		connected, err := workspace.PairWireless(ctx, *endpoint, *code)
		if err != nil {
			return err
		}
		return printJSON(map[string]any{"ok": true, "paired": true, "endpoint": connected})
	}
	if args[0] != "serve" {
		return errors.New(workspaceUsage)
	}
	flags := flag.NewFlagSet("workspace serve", flag.ContinueOnError)
	defaultSocket := filepath.Join(filepath.Dir(service.DefaultNativeSocket()), "workspace.sock")
	socket := flags.String("socket", defaultSocket, "private Unix socket")
	serial := flags.String("serial", "", "explicit authorized ADB device serial")
	jar := flags.String("jar", "", "vokit workspace helper jar path")
	if err := flags.Parse(args[1:]); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return nil
		}
		return err
	}
	if flags.NArg() != 0 {
		return errors.New("workspace serve takes flags only")
	}
	return workspace.Serve(ctx, *socket, *serial, *jar)
}
