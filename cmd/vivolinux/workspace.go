package main

import (
	"context"
	"errors"
	"flag"
	"path/filepath"

	"vivolinux/internal/service"
	"vivolinux/internal/workspace"
)

func runWorkspace(ctx context.Context, args []string) error {
	if len(args) == 0 || args[0] != "serve" {
		return errors.New("usage: vivolinux workspace serve [--socket PATH] [--serial SERIAL] [--jar PATH]")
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
